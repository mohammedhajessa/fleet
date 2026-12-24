package com.fleet.dpc.feature.remotecontrol

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.fleet.dpc.feature.devicepolicy.AndroidResetAppPreferencesGuard
import com.fleet.dpc.feature.remotecontrol.RemoteSessionManager
import java.util.concurrent.atomic.AtomicReference

/**
 * Accessibility service that provides the capture and control transport for
 * Fleet's remote session feature.
 *
 * This service is enabled once during device provisioning and runs silently.
 * It uses [takeScreenshot] (API 30+) for capture and [dispatchGesture] /
 * [performGlobalAction] for input injection. No MediaProjection.
 *
 * The service is a singleton: [activeService] holds the running instance so
 * the [RemoteSessionManager] can reach it. Like [NotificationMonitor], the
 * service existing at all is the signal that accessibility is granted.
 */
class FleetAccessibilityService : AccessibilityService() {

    private val resetPreferencesGuard by lazy { AndroidResetAppPreferencesGuard(this) }

    companion object {
        private const val TAG = "FleetA11yService"

        /**
         * How long to wait for the platform's screenshot callback.
         *
         * Bounded because a hung compositor must not wedge the capture loop for
         * ever. The previous code called `latch.await(...)` and ignored its
         * result, so a callback that never arrived produced a silent null with
         * no error code attached -- indistinguishable from a secure window.
         */
        const val SCREENSHOT_TIMEOUT_SECONDS = 5L

        /**
         * The platform's "you asked too soon" error code.
         *
         * Re-exported so the capture loop can name the condition it must treat
         * differently, without importing the framework class everywhere. This is
         * `AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`; it is
         * referenced rather than written as -3 so a platform change surfaces as a
         * compile error instead of a silently wrong constant.
         */
        const val SCREENSHOT_ERROR_INTERVAL_TOO_SHORT: Int =
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT

        /**
         * The platform's "this screen cannot be read" code (a secure window).
         *
         * The one genuine "cannot capture" answer, and the only condition that
         * justifies telling an operator the screen is unavailable.
         */
        const val SCREENSHOT_ERROR_SECURE_WINDOW: Int =
            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW

        /** The platform's "something went wrong" code, including a lost callback. */
        const val SCREENSHOT_ERROR_INTERNAL: Int =
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR

        // A press shorter than this replays as immediate movement; only a
        // longer press gets its own long-press stroke. This is also the length
        // Android's own long-press recognizer needs, so below it a separate
        // hold stroke would read as a slow tap rather than a long press.
        private const val HOLD_STROKE_MIN_MS = 200L

        // Movement speed for a drag's replayed stroke: pixels per millisecond.
        // A 400px swipe replays in ~200ms, a 900px swipe in ~450ms.
        private const val DRAG_SPEED_PX_PER_MS = 2.0f

        // The bounds a drag's movement stroke is willing to take. A quick
        // flick should read as a flick; a careful nudge should not blur into
        // one, and a marathon gesture must not outlast the framework's budget.
        private const val DRAG_MOVE_MIN_MS = 80L
        private const val DRAG_MOVE_MAX_MS = 500L

        /**
         * How long the movement stroke of a drag should take, scaled to its
         * end-to-end displacement in display pixels.
         *
         * Internal for tests: this is the pure timing policy, kept free of
         * Android types so the JVM suite can pin it down.
         */
        internal fun dragMovementMs(startX: Float, startY: Float, endX: Float, endY: Float): Long {
            val dx = endX - startX
            val dy = endY - startY
            val distance = Math.sqrt((dx * dx + dy * dy).toDouble())
            return (distance / DRAG_SPEED_PX_PER_MS).toLong().coerceIn(DRAG_MOVE_MIN_MS, DRAG_MOVE_MAX_MS)
        }

        /**
         * The index one code point before [index] in a UTF-16 string.
         *
         * Internal for tests: this keeps backspace deletion whole-character
         * without the Android runtime in the way. An emoji is a surrogate pair,
         * and `dropLast(1)` would cut it in half; this returns the boundary
         * before the last full code point.
         */
        internal fun priorCodePointIndex(text: String, index: Int): Int =
            if (index <= 0) 0 else text.offsetByCodePoints(index, -1)

        /**
         * The running service instance, or null when accessibility is off.
         *
         * This is the only way the [RemoteSessionManager] can reach the service.
         * It is set in [onServiceConnected] and cleared in [onDestroy].
         */
        val activeService = AtomicReference<FleetAccessibilityService?>(null)

        /**
         * Whether the accessibility service is currently enabled.
         */
        fun isEnabled(): Boolean = activeService.get() != null
    }

    private val screenshotExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "fleet-a11y-screenshot").apply { isDaemon = true }
        }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeService.set(this)
        Log.w(TAG, "accessibility service connected")
    }

    override fun onDestroy() {
        activeService.set(null)
        screenshotExecutor.shutdownNow()
        Log.w(TAG, "accessibility service disconnected")
        super.onDestroy()
    }

    override fun onInterrupt() {
        // No-op: this service does not provide feedback.
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        // Capture remains pull-based. The opt-in guard only examines recognized
        // Settings reset confirmation dialogs; it never records or uploads UI text.
        try {
            resetPreferencesGuard.onEvent(event)
        } catch (e: Exception) {
            Log.w(TAG, "reset guard initialization unavailable: ${e.javaClass.simpleName}")
        }
    }

    // ////////////////////////////////////////////////////////////
    // Capture

    /**
     * Takes a screenshot of the default display.
     *
     * Returns null when the screenshot cannot be taken (API < 30, secure
     * window, or a transient error). The caller is responsible for recycling
     * the returned Bitmap.
     *
     * This method must be called on a background thread.
     */
    fun takeScreenshot(): Bitmap? {
        return (takeScreenshotOutcome() as? ScreenshotOutcome.Captured)?.bitmap
    }

    /**
     * What a capture attempt produced, and why it failed when it did.
     *
     * The distinction matters and was thrown away before: the platform's most
     * common failure is `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`, which means
     * "you asked too recently", not "this screen cannot be captured". Collapsing
     * every failure into a null bitmap made a rate-limited capture
     * indistinguishable from a secure window, so the viewer was told the device
     * could not capture its screen while the only real problem was that the
     * agent was asking too fast.
     */
    sealed class ScreenshotOutcome {
        /** A frame, owned by the caller, which must recycle it. */
        data class Captured(val bitmap: Bitmap) : ScreenshotOutcome()

        /** The platform refused; [errorCode] is one of ERROR_TAKE_SCREENSHOT_*. */
        data class Failed(val errorCode: Int) : ScreenshotOutcome()

        /** The OS is too old for accessibility screenshots. */
        object Unsupported : ScreenshotOutcome()
    }

    /**
     * The platform refuses a screenshot that arrives too soon after the last
     * one, and the threshold is not documented or stable across releases and
     * OEM builds. So the rate is not hardcoded: [ScreenshotOutcome.Failed] with
     * this code is the platform telling us the floor is too low, and the capture
     * loop raises it until the complaints stop.
     */
    fun takeScreenshotOutcome(): ScreenshotOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "takeScreenshot: API < 30, cannot capture")
            return ScreenshotOutcome.Unsupported
        }
        val result = AtomicReference<ScreenshotOutcome>()
        val latch = java.util.concurrent.CountDownLatch(1)
        try {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: AccessibilityService.ScreenshotResult) {
                        var wrapped: Bitmap? = null
                        try {
                            val hardwareBuffer = screenshotResult.hardwareBuffer
                            val colorSpace = screenshotResult.colorSpace
                            wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                            // A screenshot is backed by a HardwareBuffer and wraps as
                            // Config.HARDWARE, and a hardware bitmap cannot be read by
                            // the CPU: getPixel(), the one way the frame fingerprint
                            // can look at a frame, throws IllegalStateException. That
                            // crash was swallowed by the capture loop's catch-all, so
                            // the device sent nothing at all and the viewer held a live
                            // session with a permanently blank canvas. Converting here,
                            // at the single point every consumer shares, means no
                            // consumer can trip over the GPU-only backing again.
                            val isHardware = wrapped?.config == Bitmap.Config.HARDWARE
                            try {
                                result.set(ScreenshotOutcome.Captured(
                                    if (wrapped != null && isHardware) {
                                        wrapped!!.copy(Bitmap.Config.ARGB_8888, false)
                                    } else {
                                        wrapped!!
                                    }
                                ))
                            } finally {
                                if (wrapped != null && isHardware) {
                                    wrapped!!.recycle()
                                }
                                hardwareBuffer.close()
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "takeScreenshot conversion failed: ${e.message}")
                            result.set(ScreenshotOutcome.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "takeScreenshot failed with error code $errorCode")
                        result.set(ScreenshotOutcome.Failed(errorCode))
                        latch.countDown()
                    }
                },
            )
            if (!latch.await(SCREENSHOT_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                Log.w(TAG, "takeScreenshot timed out after ${SCREENSHOT_TIMEOUT_SECONDS}s")
                return ScreenshotOutcome.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
            }
        } catch (e: Exception) {
            Log.w(TAG, "takeScreenshot failed: ${e.message}")
            return ScreenshotOutcome.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
        }
        return result.get() ?: ScreenshotOutcome.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
    }

    // ////////////////////////////////////////////////////////////
    // Control — pointer events

    /**
     * Dispatches a gesture (tap, long-press, drag, or scroll) at the given
     * coordinates.
     *
     * Coordinates are in display pixels. Returns true when the gesture was
     * dispatched.
     */
    fun dispatchGesture(
        action: String,
        x: Float,
        y: Float,
        durationMs: Long = 700L,
    ): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val description = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(description, null, null)
    }

    /**
     * Dispatches a multi-point gesture (drag or scroll).
     *
     * The path is a series of points in display pixels. Returns true when
     * the gesture was dispatched.
     */
    fun dispatchDrag(path: Path, durationMs: Long = 500L): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val description = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(description, null, null)
    }

    /**
     * Dispatches a touch drag as one continuous gesture.
     *
     * [points] holds the down position, every intermediate move, and the up
     * position, in display pixels. A single dispatchGesture cannot hold a
     * finger still and then move it, so when [holdMs] is non-trivial the press
     * becomes its own leading stroke (a long-press) and the movement is the
     * continuation -- which is what makes press-and-hold drags (moving an app
     * icon, long-pressing a list row) replay the way the operator performed
     * them. Without a hold the whole drag is one stroked path.
     *
     * Returns true when the gesture was dispatched.
     */
    fun dispatchPathDrag(points: List<PointF>, holdMs: Long): Boolean {
        if (points.isEmpty()) return false
        val start = points.first()
        if (points.size == 1) {
            // A press with no movement at all: dispatch a tap rather than a
            // zero-length drag. Callers normally send `click` for that, but a
            // degraded mid-drag edge case should still land.
            return dispatchGesture("click", start.x, start.y, durationMs = 100L)
        }

        val builder = GestureDescription.Builder()
        var startTime = 0L
        if (holdMs >= HOLD_STROKE_MIN_MS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val holdPath = Path().apply { moveTo(start.x, start.y) }
            // willContinue keeps the injected pointer down across this stroke
            // and into the movement stroke that follows.
            builder.addStroke(
                GestureDescription.StrokeDescription(holdPath, 0, holdMs, true)
            )
            startTime = holdMs
        }

        val movePath = Path().apply {
            moveTo(points[0].x, points[0].y)
            for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
        }
        builder.addStroke(
            GestureDescription.StrokeDescription(movePath, startTime, dragMovementMs(
                points.first().x, points.first().y,
                points.last().x, points.last().y,
            ))
        )
        return dispatchGesture(builder.build(), null, null)
    }

    // ////////////////////////////////////////////////////////////
    // Control — global actions

    /**
     * Performs a global action (Back, Home, Recents, etc.).
     *
     * Returns true when the action was performed.
     */
    fun performGlobalActionSafe(action: Int): Boolean {
        return try {
            performGlobalAction(action)
        } catch (e: Exception) {
            Log.w(TAG, "performGlobalAction($action) failed: ${e.message}")
            false
        }
    }

    // ////////////////////////////////////////////////////////////
    // Control — node actions

    /**
     * Finds the node at the given coordinates and performs an action on it.
     *
     * Returns true when the action was performed on a node, false when no
     * suitable node was found (caller should fall back to dispatchGesture).
     */
    fun performNodeAction(
        action: Int,
        x: Float,
        y: Float,
    ): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNodeAt(root, x, y) ?: return false
        return node.performAction(action)
    }

    /**
     * Appends text to the focused editable node.
     *
     * The viewer sends keystrokes one character at a time; replacing the field
     * with each incoming character would make typing set the field to a single
     * letter. Appending to the field's current text is what makes live typing
     * work, and it survives text the operator entered on the device before
     * opening the session.
     *
     * Returns true when the text was set.
     */
    fun appendFocusedText(text: String): Boolean {
        val node = focusedInputNode() ?: return false
        val existing = node.text?.toString().orEmpty()
        return setNodeText(node, existing + text)
    }

    /**
     * Removes the last character from the focused editable node.
     *
     * Deletion goes through code points, not UTF-16 code units: an emoji (or
     * any astral-plane character) is two code units long, and a unit-wisely
     * truncated delete would leave a lone surrogate half in the field.
     *
     * Returns true when a field was found and updated (or had nothing to
     * delete).
     */
    fun deleteLastCharFromFocusedField(): Boolean {
        val node = focusedInputNode() ?: return false
        val existing = node.text?.toString() ?: return false
        if (existing.isEmpty()) return true
        return setNodeText(
            node,
            existing.substring(0, priorCodePointIndex(existing, existing.length))
        )
    }

    /**
     * Clicks the focused node -- the closest the accessibility API comes to
     * pressing Enter on a remote field or button.
     *
     * The focused text input is clicked first (a Search action, a submit
     * button, a "reply" affordance); if nothing text-input-focusable exists,
     * whatever holds accessibility focus is clicked instead.
     *
     * Returns true when a node was clicked.
     */
    fun clickFocusedNode(): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = focusedInputNode()
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: return false
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun focusedInputNode(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun setNodeText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Finds the deepest node at the given coordinates.
     */
    private fun findNodeAt(root: AccessibilityNodeInfo, x: Float, y: Float): AccessibilityNodeInfo? {
        val bounds = android.graphics.Rect()
        root.getBoundsInScreen(bounds)
        if (!bounds.contains(x.toInt(), y.toInt())) return null

        // Check children first (deepest match wins).
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findNodeAt(child, x, y)
            if (found != null) return found
        }
        return root
    }
}
