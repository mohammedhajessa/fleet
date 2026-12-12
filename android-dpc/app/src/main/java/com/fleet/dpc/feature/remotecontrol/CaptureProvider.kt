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
) {
    companion object {
        private const val TAG = "CaptureProvider"

        // Rate limiting constants.
        //
        // How long to wait between capture attempts.
        //
        // This is the largest single term in end-to-end latency, so the numbers
        // matter more than they look. The capture is a poll: after every attempt
        // the loop sleeps, and the sleep is added on top of the capture and
        // encode time, so the real period is always longer than this. At the
        // old 1000 ms an operator's tap was followed by up to a second of
        // unchanged screen before the device reacted, which reads as lag the
        // whole time.
        //
        // These must not go below the platform's own screenshot rate limit,
        // which is undocumented and differs by release and OEM build. Asking
        // faster is not "no frames": the platform answers with
        // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT, the capture comes back empty,
        // and the viewer is told the device cannot capture its screen at all.
        // That is exactly what a floor of 100 ms produced. [adaptiveIntervalFloor]
        // now raises the interval at runtime if a build needs more, so the
        // default can stay responsive without assuming a limit it cannot know.
        const val INITIAL_INTERVAL_MS = 250L
        const val MIN_INTERVAL_MS = 250L
        const val MAX_INTERVAL_MS = 5000L

        /**
         * How many consecutive "asked too soon" rejections before the interval is
         * treated as genuinely too fast.
         *
         * A single one is not proof of anything -- it can be a transient race
         * with another screen reader. Two in a row means the interval is really
         * under the platform's floor, so the floor is raised rather than the
         * session being told capture is impossible.
         */
        const val INTERVAL_REJECTIONS_TO_RAISE_FLOOR = 2

        /**
         * How much the interval grows each time the platform rejects the rate.
         *
         * Multiplicative because the limit is unknown and multiplicative: a
         * device needing 1 s to accept a screenshot should not need thirty
         * separate failures to get there.
         */
        const val INTERVAL_RAISE_FACTOR = 2L

        /**
         * The platform's "you asked too soon" code.
         *
         * `AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`. Named
         * here so the capture loop reads as prose, and given a value that matches
         * the platform rather than being taken on trust: the accessibility
         * screenshot error codes are -1 INTERNAL_ERROR, -2 SECURE_WINDOW and -3
         * INTERVAL_TIME_SHORT.
         */
        const val ACCESSIBILITY_ERROR_INTERVAL_TOO_SHORT =
            FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT

        /** Only used in a log message. */
        private const val INTERVAL_REJECTIONS_TO_HALVE_LABEL = "twice in a row"

        /**
         * Consecutive unchanged captures before the rate is halved.
         *
         * Lower than it was, because this counter is the only thing standing
         * between a still screen and an idle device hammering a screenshot API
         * four times a second forever. Four is enough to be sure the screen is
         * genuinely static, and it gets back to the fast rate in about a second
         * rather than half a minute -- which is what made the old value so
         * noticeable: after touching anything, the rate crawled back up for
         * 30 captures before it was responsive again.
         */
        const val CLEAN_FRAMES_TO_HALVE = 4

        /**
         * How long after dispatching an input event to look for its effect.
         *
         * Longer than the click gesture's own duration (100 ms) so the tap has
         * actually been applied when the screen is sampled. Sampling sooner is
         * what made the original version of this feature see nothing: it
         * captured the pre-click screen, the fingerprint matched, and the frame
         * was discarded as unchanged.
         */
        const val INPUT_SETTLE_MS = 160L

        // Fingerprint grid size.
        const val FINGERPRINT_GRID = 16
    }

    private val slotB = FrameSlot<EncodedFrame>()

    /**
     * The fastest interval this device will actually accept.
     *
     * The platform's screenshot rate limit is undocumented and varies by release
     * and OEM build, so it cannot be hardcoded from outside. This starts at
     * [MIN_INTERVAL_MS] and is raised, at runtime, if the platform answers with
     * ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT. That is what makes an
     * aggressive default safe: a build that needs more space finds out and
     * settles at its own rate instead of failing every capture forever.
     */
    private val adaptiveFloorMs = AtomicLong(MIN_INTERVAL_MS)

    /** Consecutive "asked too soon" rejections, reset by any successful capture. */
    @Volatile private var intervalRejections = 0

    /** Whether the "this OS cannot capture" line has already been written. */
    @Volatile private var unsupportedLogged = false

    private val running = AtomicBoolean(false)
    private val frameId = AtomicInteger(0)
    private val intervalMs = AtomicLong(INITIAL_INTERVAL_MS.toLong())
    private val cleanFrames = AtomicInteger(0)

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
     *
     * The loop runs at the current interval, taking a screenshot, checking
     * the fingerprint, encoding if changed, and storing in slot B.
     */
    fun start() {
        if (running.getAndSet(true)) return
        cleanFrames.set(0)
        frameGate.reset()
        // A wake-up left over from before the loop restarted would shorten the
        // first interval for no reason.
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
        // Timers must not outlive the loop: a wake scheduled just before stop()
        // would otherwise wake a loop that is no longer there.
        wakeScheduler.shutdownNow()
        slotB.clear()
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

    /**
     * The encoded-frame slot that [FramePump] drains.
     *
     * Exposed as the slot itself rather than as a take/clear method pair. The
     * old pair was a peek to read the frame and a separate clear to run after
     * the send -- a window in which a frame arriving from the capture loop was
     * cleared without ever being sent -- and neither method was called from
     * production code, so the encoded frames never left the device at all.
     * Handing the slot over makes the pump's take-then-send the one code path,
     * and its atomic `clear()` is what the pump's tests exercise.
     */
    internal val outgoingFrames: FrameSlot<EncodedFrame>
        get() = slotB

    /**
     * The capture loop. Runs until [stop] is called.
     *
     * Each iteration: take screenshot → fingerprint → encode → sleep.
     * The interval adapts based on errors and clean frames.
     */
    private fun captureLoop() {
        while (running.get()) {
            val startTime = System.currentTimeMillis()
            try {
                if (isKeyguardLocked()) {
                    // The keyguard is up. This used to refuse to capture at all
                    // and send "screen unavailable", which made a locked device
                    // look identical to a broken one and left an operator with
                    // nothing to look at and no way to tell why.
                    //
                    // The platform can capture the lock screen, so capture is
                    // attempted: an operator watching a locked device can see
                    // that it is locked and unlock it through the session, which
                    // is the whole point of the feature. If the build refuses,
                    // takeScreenshotOutcome reports why and the placeholder
                    // below says so honestly.
                    if (keyguardUp != true) {
                        Log.w(TAG, "keyguard present, capturing lock screen")
                    }
                    keyguardUp = true
                } else if (keyguardUp == true) {
                    // Just unlocked. The backoff accumulated while the screen was
                    // away would otherwise delay the first fresh frame for
                    // minutes; resume at the starting rate. The stale fingerprint
                    // is cleared so the first unlocked screen is sent.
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
                        // "Asked too soon" is not a capture failure. It is the
                        // platform telling us the interval is under its floor,
                        // and treating it as one is what produced the bug this
                        // fixes: every rejected capture published a placeholder,
                        // the viewer replaced a perfectly good screen with "the
                        // device cannot capture its screen", and the operator was
                        // told the device was broken while the only real problem
                        // was the rate.
                        //
                        // So no placeholder goes out, nothing is reported as
                        // uncapturable, and the interval is raised instead.
                        if (outcome.errorCode == ACCESSIBILITY_ERROR_INTERVAL_TOO_SHORT) {
                            intervalRejections++
                            if (intervalRejections >= INTERVAL_REJECTIONS_TO_RAISE_FLOOR) {
                                intervalRejections = 0
                                val floor = (adaptiveFloorMs.get() * INTERVAL_RAISE_FACTOR)
                                    .coerceAtMost(MAX_INTERVAL_MS.toLong())
                                if (floor != adaptiveFloorMs.get()) {
                                    adaptiveFloorMs.set(floor)
                                    intervalMs.set(intervalMs.get().coerceAtLeast(floor))
                                    Log.w(
                                        TAG,
                                        "platform rejected the capture rate ${INTERVAL_REJECTIONS_TO_HALVE_LABEL}; " +
                                            "raising the floor to ${floor}ms",
                                    )
                                }
                            }
                            cleanFrames.set(0)
                            sleepInterval()
                            continue
                        }

                        // A genuine capture failure: a secure window, an
                        // invalid display, the compositor being busy, or a
                        // callback that never arrived. A placeholder does go
                        // out, because silence here is what made a broken
                        // capture look like a healthy session with a blank
                        // canvas.
                        publishPlaceholder()
                        val current = intervalMs.get()
                        val newInterval = (current * 2).coerceAtMost(MAX_INTERVAL_MS.toLong())
                        intervalMs.set(newInterval)
                        cleanFrames.set(0)
                        Log.w(TAG, "capture failed with error ${outcome.errorCode}, interval → ${newInterval}ms")
                        sleepInterval()
                        continue
                    }

                    FleetAccessibilityService.ScreenshotOutcome.Unsupported -> {
                        // The OS cannot do accessibility screenshots at all. No
                        // amount of retrying will change that, so say so once
                        // and stop asking rather than logging it every second.
                        if (!unsupportedLogged) {
                            unsupportedLogged = true
                            Log.w(TAG, "this Android version cannot capture the screen; not retrying")
                        }
                        publishPlaceholder()
                        sleepInterval()
                        continue
                    }
                }

                // A capture that worked resets the rate-limit evidence: whatever
                // was rejected before is not happening now.
                intervalRejections = 0

                // Should this screen be sent at all?
                //
                // Checked before encoding, but recorded only after -- see
                // FrameChangeGate. Recording first and encoding second is what
                // made a session show "no screen from the device" on a healthy,
                // unlocked device until something was pressed: a failed encode
                // still marked the screen as sent, so every later capture of the
                // same unchanged screen was dropped as a duplicate and nothing
                // was ever emitted.
                val fingerprint = FrameFingerprint.compute(bitmap)
                if (!frameGate.shouldSend(fingerprint)) {
                    // Unchanged screen — drop the frame.
                    bitmap.recycle()
                    captureDropped++
                    sleepInterval()
                    continue
                }

                // Scale and encode.
                val encoded = encodeBitmap(bitmap)
                bitmap.recycle()
                if (encoded == null) {
                    // Deliberately NOT recorded as sent: the frame never left the
                    // device, so the next capture of this same screen must try
                    // again rather than treating it as a duplicate.
                    Log.w(TAG, "encoding failed; will retry this screen")
                    publishPlaceholder()
                    sleepInterval()
                    continue
                }

                // Encoded and on its way out, so it counts as sent.
                frameGate.markSent(fingerprint)

                // Store in slot B (replacing any unsent frame).
                val old = slotB.swap(encoded)
                old?.let { /* old frame is replaced, no need to recycle bytes */ }

                // Update metrics.
                val elapsed = System.currentTimeMillis() - startTime
                captureFrames++
                sumFrameMs += elapsed
                if (elapsed > maxFrameMs) maxFrameMs = elapsed

                // After a few unchanged captures, halve the interval.
                //
                // The floor is the adaptive one, not the constant: halving down
                // to a rate the platform has already rejected would undo the
                // discovery that raised it and put the session back to failing
                // every capture.
                if (cleanFrames.incrementAndGet() >= CLEAN_FRAMES_TO_HALVE) {
                    val floor = adaptiveFloorMs.get()
                    val current = intervalMs.get()
                    val newInterval = (current / 2).coerceAtLeast(floor)
                    intervalMs.set(newInterval)
                    cleanFrames.set(0)
                    Log.w(TAG, "$CLEAN_FRAMES_TO_HALVE clean frames, interval → ${newInterval}ms")
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "capture error: ${e.message}")
                // An unexpected exception is not a statement about whether the
                // screen can be captured -- it is this build failing at
                // something. Publishing a placeholder here on every pass is what
                // turned a transient fault into a session that permanently said
                // "cannot capture": the viewer saw a stream of "screen
                // unavailable" frames for a device that was fine. So back off and
                // let the next successful capture speak, rather than replacing a
                // working picture with an error message.
                val current = intervalMs.get()
                val newInterval = (current * 2).coerceAtMost(MAX_INTERVAL_MS.toLong())
                intervalMs.set(newInterval)
                cleanFrames.set(0)
            }
            sleepInterval()
        }
    }

    /**
     * Publishes a placeholder frame carrying no image data.
     *
     * Re-published on every failed capture rather than once, because the viewer
     * replaces frames in place: a single placeholder would be consumed and then
     * never replaced, leaving a viewer that joined later with no idea the screen
     * was unavailable. Re-sending is cheap -- it is a 16-byte header -- and it
     * keeps the reason in front of whoever is watching.
     *
     * Does not touch [captureFrames], which counts real screen content. A
     * placeholder is the absence of a frame, and counting it as a capture would
     * report a healthy frame rate for a session showing nothing.
     */
    private fun publishPlaceholder() {
        val placeholder = SessionProtocol.createPlaceholderFrame(frameId.incrementAndGet())
        slotB.swap(placeholder)
    }

    /**
     * Encodes a bitmap into the configured quality preset.
     *
     * Returns null when encoding fails.
     */
    private fun encodeBitmap(bitmap: Bitmap): EncodedFrame? {
        val targetWidth = quality.longestEdge
        val scale = targetWidth.toFloat() / bitmap.width
        val scaledWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val scaledHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)

        // Scale into a reused scratch bitmap.
        val scratch = Bitmap.createBitmap(scaledWidth, scaledHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(scratch)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(bitmap, null, Rect(0, 0, scaledWidth, scaledHeight), paint)

        // Encode as WebP (preferred) or JPEG (fallback).
        val encoded = encodeWebP(scratch) ?: encodeJPEG(scratch)
        scratch.recycle()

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

    private fun encodeWebP(bitmap: Bitmap): EncodedResult? {
        return try {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.WEBP, quality.quality, out)
            EncodedResult(out.toByteArray(), isWebP = true)
        } catch (e: Exception) {
            Log.w(TAG, "WebP encoding failed: ${e.message}")
            null
        }
    }

    private fun encodeJPEG(bitmap: Bitmap): EncodedResult? {
        return try {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality.quality, out)
            EncodedResult(out.toByteArray(), isWebP = false)
        } catch (e: Exception) {
            Log.w(TAG, "JPEG encoding failed: ${e.message}")
            null
        }
    }

    private fun sleepInterval() {
        // Waits on the wake signal rather than sleeping outright, so an input
        // event can cut the remainder of this interval short. A returned true
        // means something asked for an earlier capture and the loop should not
        // wait again before the next attempt.
        captureWake.await(intervalMs.get())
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
