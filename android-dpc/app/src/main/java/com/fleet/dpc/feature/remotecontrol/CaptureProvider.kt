package com.fleet.dpc.feature.remotecontrol

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import com.fleet.dpc.feature.remotecontrol.CaptureWake
import com.fleet.dpc.feature.remotecontrol.DelayedCaptureWake
import com.fleet.dpc.feature.remotecontrol.EncodedFrame
import com.fleet.dpc.feature.remotecontrol.FrameChangeGate
import com.fleet.dpc.feature.remotecontrol.FrameFingerprint
import com.fleet.dpc.feature.remotecontrol.FramePump
import com.fleet.dpc.feature.remotecontrol.FrameSlot
import com.fleet.dpc.feature.remotecontrol.SessionProtocol
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Captures frames from the device screen and encodes them for transmission.
 *
 * The capture pipeline:
 * 1. [FleetAccessibilityService.takeScreenshot] → raw bitmap (slot A)
 * 2. 16×16 grid fingerprint → drop if unchanged
 * 3. Scale into reused scratch bitmap
 * 4. WebP/JPEG encode → encoded frame (slot B)
 * 5. Sender loop picks up the encoded frame
 *
 * Rate limiting: starts at 1 FPS. On ERROR_TAKE_SCREENSHOT_INTERACTION_BUSY,
 * the interval doubles (up to 5s). After 30 clean frames, the interval halves.
 * The real ceiling on this host is unknown, so it is measured at runtime.
 *
 * All bitmaps are released on every path including errors — a leaked frame
 * is a leaked 10 MB screen buffer.
 */
class CaptureProvider(
    private val service: FleetAccessibilityService,
    private val quality: RemoteSessionQuality,
    private val adaptiveController: AdaptiveStreamController = AdaptiveStreamController(quality.name),
) {
    companion object {
        private const val TAG = "CaptureProvider"

        // Rate limiting constants.
        //
        // How long to wait between capture attempts.
        //
        // This is the largest single term in end-to-end latency, so the numbers
        // matter more than they look. The capture loop now uses deadline pacing
        // (`remaining = targetInterval - elapsed`) rather than sleeping the full
        // interval after encoding, so capture+encode work no longer drags FPS
        // below the platform ceiling.
        //
        // [adaptiveFloorMs] steps gently up via AdaptiveStreamController's floor
        // ladder (250 -> 340 -> 420 -> 550...) instead of doubling straight to
        // 500 ms on an Android 12-16 333 ms limit.
        const val INITIAL_INTERVAL_MS = 250L
        const val MIN_INTERVAL_MS = 250L
        const val MAX_INTERVAL_MS = 5000L

        /**
         * How many consecutive "asked too soon" rejections before the interval is
         * treated as genuinely too fast.
         */
        const val INTERVAL_REJECTIONS_TO_RAISE_FLOOR = 2

        /** Retained for compatibility with rate-limit characterization tests. */
        const val INTERVAL_RAISE_FACTOR = 2L

        /**
         * The platform's "you asked too soon" code.
         */
        const val ACCESSIBILITY_ERROR_INTERVAL_TOO_SHORT =
            FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT

        /** Only used in a log message. */
        private const val INTERVAL_REJECTIONS_TO_HALVE_LABEL = "twice in a row"

        /**
         * Consecutive clean captures before halving back toward the floor.
         */
        const val CLEAN_FRAMES_TO_HALVE = 4

        /**
         * Consecutive successful captures before gently probing one step lower
         * on the platform floor ladder in case an earlier rejection was transient.
         */
        const val SUCCESSES_TO_PROBE_FLOOR = 40

        /**
         * How long after dispatching an input event to look for its effect.
         */
        const val INPUT_SETTLE_MS = 160L

        // Fingerprint grid size.
        const val FINGERPRINT_GRID = 16
    }

    private val slotB = FrameSlot<EncodedFrame>()

    /**
     * The fastest interval this device will actually accept.
     */
    private val adaptiveFloorMs = AtomicLong(MIN_INTERVAL_MS)

    /** Consecutive "asked too soon" rejections, reset by any successful capture. */
    @Volatile private var intervalRejections = 0

    /** Consecutive successful screenshots since last rate rejection. */
    @Volatile private var consecutiveSuccesses = 0

    /** Whether the "this OS cannot capture" line has already been written. */
    @Volatile private var unsupportedLogged = false

    private val running = AtomicBoolean(false)
    private val frameId = AtomicInteger(0)
    private val intervalMs = AtomicLong(INITIAL_INTERVAL_MS.toLong())
    private val cleanFrames = AtomicInteger(0)

    /** Reusable scaled bitmap & output buffer (capture thread only) to avoid per-frame GC spikes. */
    private var reusableScratch: Bitmap? = null
    private var reusableCanvas: Canvas? = null
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val encodeBuffer = ByteArrayOutputStream(64 * 1024)

    /** Whether the last pass ran while the keyguard was up.
     *  Null means the screen state has not been sampled yet this session. */
    private var keyguardUp: Boolean? = null

    private val frameGate = FrameChangeGate()
    private var captureThread: Thread? = null

    // Metrics (reported at 1 Hz).
    @Volatile var captureFrames: Long = 0L
        private set
    @Volatile var captureDropped: Long = 0L
        private set
    @Volatile var maxFrameMs: Long = 0L
        private set
    @Volatile var sumFrameMs: Long = 0L
        private set

    /**
     * Starts the capture loop on a background thread.
     */
    fun start() {
        if (running.getAndSet(true)) return
        cleanFrames.set(0)
        consecutiveSuccesses = 0
        frameGate.reset()
        captureWake.reset()
        captureThread = Thread({ captureLoop() }, "remote-capture").apply {
            isDaemon = true
            start()
        }
        Log.w(TAG, "capture started at ${intervalMs.get()}ms interval")
    }

    /**
     * Stops the capture loop and releases all bitmaps.
     */
    fun stop() {
        running.set(false)
        captureThread?.interrupt()
        captureThread = null
        wakeScheduler.shutdownNow()
        slotB.clear()
        reusableScratch?.recycle()
        reusableScratch = null
        reusableCanvas = null
        Log.w(TAG, "capture stopped")
    }

    /**
     * Whether the lock screen is up right now, asked of the accessibility
     * service's own context. False on any failure to query, so an observer
     * that misfires never blocks capture of an actually-usable screen.
     */
    private fun isKeyguardLocked(): Boolean {
        return try {
            val keyguard = service.getSystemService(android.app.KeyguardManager::class.java)
            keyguard?.isKeyguardLocked == true
        } catch (e: Exception) {
            Log.w(TAG, "keyguard query failed: ${e.message}")
            false
        }
    }

    internal val outgoingFrames: FrameSlot<EncodedFrame>
        get() = slotB

    /**
     * The capture loop. Runs until [stop] is called.
     *
     * Each iteration: take screenshot → fingerprint → encode → deadline-paced wait.
     */
    private fun captureLoop() {
        while (running.get()) {
            val startTime = System.currentTimeMillis()
            try {
                if (isKeyguardLocked()) {
                    if (keyguardUp != true) {
                        Log.w(TAG, "keyguard present, capturing lock screen")
                    }
                    keyguardUp = true
                } else if (keyguardUp == true) {
                    keyguardUp = false
                    intervalMs.set(INITIAL_INTERVAL_MS.coerceAtLeast(adaptiveFloorMs.get()))
                    frameGate.reset()
                    cleanFrames.set(0)
                    Log.w(TAG, "keyguard dismissed, capture resuming at ${intervalMs.get()}ms")
                }

                val outcome = service.takeScreenshotOutcome()
                val bitmap = when (outcome) {
                    is FleetAccessibilityService.ScreenshotOutcome.Captured -> outcome.bitmap

                    is FleetAccessibilityService.ScreenshotOutcome.Failed -> {
                        if (outcome.errorCode == ACCESSIBILITY_ERROR_INTERVAL_TOO_SHORT) {
                            intervalRejections++
                            consecutiveSuccesses = 0
                            if (intervalRejections >= INTERVAL_REJECTIONS_TO_RAISE_FLOOR) {
                                intervalRejections = 0
                                val currentFloor = adaptiveFloorMs.get()
                                val nextFloor = AdaptiveStreamController.nextPlatformFloorMs(currentFloor)
                                    .coerceAtMost(MAX_INTERVAL_MS)
                                if (nextFloor != currentFloor) {
                                    adaptiveFloorMs.set(nextFloor)
                                    intervalMs.set(intervalMs.get().coerceAtLeast(nextFloor))
                                    Log.w(
                                        TAG,
                                        "platform rejected the capture rate ${INTERVAL_REJECTIONS_TO_HALVE_LABEL}; " +
                                            "stepping floor to ${nextFloor}ms",
                                    )
                                }
                            }
                            cleanFrames.set(0)
                            sleepRemaining(startTime)
                            continue
                        }

                        publishPlaceholder()
                        val current = intervalMs.get()
                        val newInterval = (current * 2).coerceAtMost(MAX_INTERVAL_MS)
                        intervalMs.set(newInterval)
                        cleanFrames.set(0)
                        consecutiveSuccesses = 0
                        Log.w(TAG, "capture failed with error ${outcome.errorCode}, interval → ${newInterval}ms")
                        sleepRemaining(startTime)
                        continue
                    }

                    FleetAccessibilityService.ScreenshotOutcome.Unsupported -> {
                        if (!unsupportedLogged) {
                            unsupportedLogged = true
                            Log.w(TAG, "this Android version cannot capture the screen; not retrying")
                        }
                        publishPlaceholder()
                        sleepRemaining(startTime)
                        continue
                    }
                }

                intervalRejections = 0
                consecutiveSuccesses++
                if (consecutiveSuccesses >= SUCCESSES_TO_PROBE_FLOOR) {
                    consecutiveSuccesses = 0
                    val currentFloor = adaptiveFloorMs.get()
                    if (currentFloor > MIN_INTERVAL_MS) {
                        val lowerFloor = AdaptiveStreamController.previousPlatformFloorMs(currentFloor)
                            .coerceAtLeast(MIN_INTERVAL_MS)
                        adaptiveFloorMs.set(lowerFloor)
                        if (intervalMs.get() > lowerFloor) {
                            intervalMs.set(lowerFloor)
                        }
                    }
                }

                val fingerprint = FrameFingerprint.compute(bitmap)
                if (!frameGate.shouldSend(fingerprint)) {
                    bitmap.recycle()
                    captureDropped++
                    sleepRemaining(startTime)
                    continue
                }

                val spec = adaptiveController.snapshot().spec
                val encoded = encodeBitmap(bitmap, spec)
                bitmap.recycle()
                if (encoded == null) {
                    Log.w(TAG, "encoding failed; will retry this screen")
                    publishPlaceholder()
                    sleepRemaining(startTime)
                    continue
                }

                frameGate.markSent(fingerprint)
                slotB.swap(encoded)

                val elapsed = System.currentTimeMillis() - startTime
                captureFrames++
                sumFrameMs += elapsed
                if (elapsed > maxFrameMs) maxFrameMs = elapsed

                if (cleanFrames.incrementAndGet() >= CLEAN_FRAMES_TO_HALVE) {
                    val floor = adaptiveFloorMs.get()
                    val current = intervalMs.get()
                    val newInterval = (current / 2).coerceAtLeast(floor)
                    intervalMs.set(newInterval)
                    cleanFrames.set(0)
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "capture error: ${e.message}")
                val current = intervalMs.get()
                val newInterval = (current * 2).coerceAtMost(MAX_INTERVAL_MS)
                intervalMs.set(newInterval)
                cleanFrames.set(0)
                consecutiveSuccesses = 0
            }
            sleepRemaining(startTime)
        }
    }

    private fun publishPlaceholder() {
        val placeholder = SessionProtocol.createPlaceholderFrame(frameId.incrementAndGet())
        slotB.swap(placeholder)
    }

    /**
     * Encodes a bitmap using the active adaptive [AdaptiveStreamController.StreamSpec].
     *
     * Scales by true longest edge `max(width, height)` without upscaling and reuses
     * the scratch bitmap & output buffer to minimize GC churn.
     */
    private fun encodeBitmap(bitmap: Bitmap, spec: AdaptiveStreamController.StreamSpec): EncodedFrame? {
        val longest = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        val scale = (spec.longestEdge.toFloat() / longest).coerceAtMost(1.0f)
        val scaledWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val scaledHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)

        var scratch = reusableScratch
        if (scratch == null || scratch.isRecycled || scratch.width != scaledWidth || scratch.height != scaledHeight) {
            scratch?.recycle()
            scratch = Bitmap.createBitmap(scaledWidth, scaledHeight, Bitmap.Config.ARGB_8888)
            reusableScratch = scratch
            reusableCanvas = Canvas(scratch)
        }
        reusableCanvas?.drawBitmap(bitmap, null, Rect(0, 0, scaledWidth, scaledHeight), scalePaint)

        val encoded = encodeWebP(scratch, spec.webpQuality) ?: encodeJPEG(scratch, spec.webpQuality)

        return encoded?.let {
            EncodedFrame(
                frameId = frameId.incrementAndGet(),
                width = scaledWidth,
                height = scaledHeight,
                capturedAtUnixSeconds = (System.currentTimeMillis() / 1000).toInt(),
                codec = if (it.isWebP) EncodedFrame.Codec.WEBP else EncodedFrame.Codec.JPEG,
                flags = 0x00,
                data = it.bytes,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun encodeWebP(bitmap: Bitmap, webpQuality: Int): EncodedResult? {
        return try {
            encodeBuffer.reset()
            val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
            bitmap.compress(format, webpQuality, encodeBuffer)
            EncodedResult(encodeBuffer.toByteArray(), isWebP = true)
        } catch (e: Exception) {
            Log.w(TAG, "WebP encoding failed: ${e.message}")
            null
        }
    }

    private fun encodeJPEG(bitmap: Bitmap, jpegQuality: Int): EncodedResult? {
        return try {
            encodeBuffer.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, encodeBuffer)
            EncodedResult(encodeBuffer.toByteArray(), isWebP = false)
        } catch (e: Exception) {
            Log.w(TAG, "JPEG encoding failed: ${e.message}")
            null
        }
    }

    private fun sleepRemaining(iterationStartMs: Long) {
        val adaptiveTarget = adaptiveController.snapshot().spec.minIntervalMs
        val targetInterval = maxOf(intervalMs.get(), adaptiveTarget)
        val elapsed = System.currentTimeMillis() - iterationStartMs
        val waitMs = AdaptiveStreamController.computeSleepMs(targetInterval, elapsed)
        if (waitMs > 0L) {
            captureWake.await(waitMs)
        }
    }

    /**
     * Asks the loop to capture again as soon as it can, rather than waiting out
     * the current interval.
     *
     * This is what removes the delay between an operator acting and the screen
     * updating. The poll rate bounds how *often* the device can notice a change;
     * it says nothing about how quickly it notices one that has already
     * happened. An operator who taps a button has produced the change already,
     * so waiting out the remainder of a sleep adds pure dead time to an
     * interaction -- and at the old 1 s rate that dead time was most of a second.
     *
     * The wait is an interruptible timed wait on a shared lock rather than a
     * plain Thread.sleep, so a signal arriving mid-interval cuts the sleep short
     * without the caller having to wait for the interval to finish, and several
     * signals arriving close together collapse into the one capture that
     * follows rather than queueing up.
     *
     * The previous implementation of this existed and was reverted: it captured
     * immediately, which sampled the screen *before* the click's gesture had
     * finished being dispatched. That produced a fingerprint identical to the
     * pre-click screen, the frame was dropped as unchanged, and the operator saw
     * nothing happen -- the "view and control trouble in the field" that rolled
     * back DPC 1.0.78. Nothing here changes what is sampled or when it is
     * dispatched; it only shortens the wait before the next sample.
     */
    fun requestCaptureNow() {
        captureWake.request()
    }

    /**
     * Sends the current screen again, even if it has not changed.
     *
     * The change-detection gate normally suppresses an unchanged screen, which is
     * right while one viewer is watching -- resending an identical frame is
     * wasted bandwidth. It is wrong when a *new* viewer attaches: that viewer
     * has an empty canvas, because the frame it would have needed went to the
     * previous one before it existed.
     *
     * With the gate still holding the old fingerprint, the new viewer is shown
     * nothing at all, indefinitely, on a session that is working perfectly. The
     * screen only appears once something on the device happens to change it,
     * which is why this looked like the device refusing to capture: an operator
     * reloading the page, or switching to another tab and back, and getting
     * "no screen from the device" with nothing wrong with the device at all.
     *
     * So forget what was sent and capture now.
     */
    fun resendCurrentScreen() {
        frameGate.reset()
        captureWake.request()
    }

    /**
     * Asks for a capture [INPUT_SETTLE_MS] after an input event was dispatched.
     *
     * The delay is not optional. An accessibility gesture is applied
     * asynchronously, so a capture requested at the instant of dispatch samples
     * the screen as it was *before* the tap; that frame is identical to the
     * previous one, the fingerprint check drops it as unchanged, and the
     * operator sees nothing happen at all. Requesting one the same way is what
     * the reverted 1.0.78 build did, and it is why this is here rather than a
     * bare request.
     *
     * Requests coalesce: a drag or a held key dispatches many events, and the
     * screen only settles once.
     */
    fun requestCaptureAfterInput() {
        delayedWake.requestAfter(INPUT_SETTLE_MS)
    }

    private val captureWake = CaptureWake()

    /**
     * Carries the delayed wake-ups.
     *
     * A single daemon thread: these are millisecond-scale timers, so a shared
     * scheduler avoids a thread per input event and still cannot outlive the
     * process. Declared before [delayedWake] because the latter is built from it.
     */
    private val wakeScheduler: java.util.concurrent.ScheduledExecutorService =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "remote-capture-wake").apply { isDaemon = true }
        }

    private val delayedWake = DelayedCaptureWake(captureWake, wakeScheduler)

    private data class EncodedResult(
        val bytes: ByteArray,
        val isWebP: Boolean,
    )
}

/**
 * Quality presets for remote session capture.
 */
data class RemoteSessionQuality(
    val name: String,
    val longestEdge: Int,
    val quality: Int,
) {
    companion object {
        val LOW = RemoteSessionQuality("low", 640, 50)
        val BALANCED = RemoteSessionQuality("balanced", 1080, 70)
        val HIGH = RemoteSessionQuality("high", 1440, 85)

        fun fromName(name: String): RemoteSessionQuality = when (name) {
            "low" -> LOW
            "high" -> HIGH
            else -> BALANCED
        }
    }
}
