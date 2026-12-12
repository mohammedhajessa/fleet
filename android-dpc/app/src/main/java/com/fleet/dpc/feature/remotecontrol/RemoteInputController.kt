package com.fleet.dpc.feature.remotecontrol

import android.content.Context
import android.graphics.PointF
import android.os.Build
import android.util.Size
import org.json.JSONObject

/** Per-session Accessibility input/drag state; session authorization, acks and timing stay in RemoteSessionManager. */
internal class RemoteInputController(private val context: Context) {
    private companion object {
        const val ACTION_CLICK = "click"
        const val ACTION_LONG_CLICK = "long_click"
        const val ACTION_DOWN = "down"
        const val ACTION_MOVE = "move"
        const val ACTION_UP = "up"
        const val ACTION_SCROLL = "scroll"
        const val NAV_BACK = "back"
        const val NAV_HOME = "home"
        const val NAV_RECENTS = "recents"
    }

    private var dragActive = false
    private var dragPoints: ArrayList<PointF> = ArrayList()
    private var dragHoldMs = 0L

    /**
     * Drops any input the loop was mid-way through, and begins a new stream.
     *
     * Called when a new session or a new device connection starts, so a drag
     * the device was replaying for a viewer that has gone does not fire into a
     * session it no longer belongs to.
     *
     * Input ordering is not tracked here on purpose; see the session input handler for why the
     * sequence number cannot gate anything on this transport.
     */
    fun resetInputState() {
        dragActive = false
        dragPoints = ArrayList()
        dragHoldMs = 0L
    }

    fun handlePointerInput(payload: JSONObject) {
        val action = payload.optString("action")
        // The viewer reports positions normalized to the frame it was looking
        // at: (0,0) is the top-left of the whole screen and (1,1) the
        // bottom-right. Accessibility coordinates and dispatchGesture speak in
        // display pixels, so the conversion happens here, at the single point
        // every pointer action shares. Dispatching the raw normalized values
        // sent every click to pixel (0,0) -- the top-left corner of the
        // display -- which read as "click does nothing" with no visible error.
        val normalizedX = payload.optDouble("x", 0.5).toFloat()
        val normalizedY = payload.optDouble("y", 0.5).toFloat()
        val size = displaySize()
        val x = normalizedX * size.width
        val y = normalizedY * size.height

        val service = FleetAccessibilityService.activeService.get() ?: return

        when (action) {
            ACTION_CLICK -> {
                // Try node action first, fall back to gesture.
                val nodeAction = android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                if (!service.performNodeAction(nodeAction, x, y)) {
                    service.dispatchGesture(action, x, y, durationMs = 100)
                }
            }
            ACTION_LONG_CLICK -> {
                val nodeAction = android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK
                if (!service.performNodeAction(nodeAction, x, y)) {
                    service.dispatchGesture(action, x, y, durationMs = 700)
                }
            }
            ACTION_SCROLL -> {
                val dy = payload.optDouble("dy", 0.0).toFloat()
                val nodeAction = if (dy < 0) {
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (!service.performNodeAction(nodeAction, x, y)) {
                    // Fall back to a swipe gesture.
                    val path = android.graphics.Path().apply {
                        moveTo(x, y)
                        lineTo(x, y + dy * 200)
                    }
                    service.dispatchDrag(path)
                }
            }
            ACTION_DOWN, ACTION_MOVE, ACTION_UP ->
                handleDragAction(action, x, y, payload)
        }
    }

    /**
     * Accumulates the points of an in-progress drag and dispatches it once the
     * viewer's `down`/`move`/`up` trio is complete.
     *
     * `down` opens the gesture at the press position (the viewer has already
     * applied its own click-vs-drag slop, so a sequence arriving here is a
     * drag by definition). Each `move` appends a point; the path is replayed
     * on `up` as a single injected gesture, with the press duration the viewer
     * reported as a long-press hold when it was significant.
     */
    private fun handleDragAction(action: String, x: Float, y: Float, payload: JSONObject) {
        when (action) {
            ACTION_DOWN -> {
                // The viewer sends `down` once, after its slop is passed. A
                // second `down` before an `up` means the viewer reset
                // mid-gesture; finishing whatever was held makes the old drag
                // land instead of being silently dropped.
                finishActiveDrag()
                dragPoints = ArrayList()
                dragPoints.add(PointF(x, y))
                dragHoldMs = payload.optLong("hold_ms", 0L).coerceIn(0L, 2000L)
                dragActive = true
            }
            ACTION_MOVE -> {
                if (dragActive) dragPoints.add(PointF(x, y))
            }
            ACTION_UP -> {
                if (dragActive) {
                    dragPoints.add(PointF(x, y))
                    finishActiveDrag()
                }
            }
        }
    }

    private fun finishActiveDrag() {
        if (!dragActive) {
            dragPoints.clear()
            dragHoldMs = 0L
            return
        }
        dragActive = false
        val points = dragPoints
        dragPoints = ArrayList()
        val holdMs = dragHoldMs
        dragHoldMs = 0L
        if (points.isEmpty()) return
        val service = FleetAccessibilityService.activeService.get() ?: return
        service.dispatchPathDrag(points, holdMs)
    }

    /**
     * The default display's pixel dimensions in its current orientation.
     *
     * Coordinates dispatched through the accessibility service are resolved in
     * this space, which is what normalized viewer coordinates get scaled to.
     */
    private fun displaySize(): Size {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Size(bounds.width(), bounds.height())
        } else {
            @Suppress("DEPRECATION")
            val metrics = android.util.DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            Size(metrics.widthPixels, metrics.heightPixels)
        }
    }

    fun handleTextInput(payload: JSONObject) {
        val text = payload.optString("text")
        if (text.isEmpty()) return
        val service = FleetAccessibilityService.activeService.get() ?: return
        // Append, never replace: the viewer sends keystrokes one at a time, and
        // ACTION_SET_TEXT replacement would collapse each keypress to the field
        // containing a single letter (see appendFocusedText).
        service.appendFocusedText(text)
    }

    fun handleKeyInput(payload: JSONObject) {
        val key = payload.optString("key")
        val service = FleetAccessibilityService.activeService.get() ?: return
        when (key) {
            "backspace" -> {
                // Drop the last character from the focused field, whole code
                // point at a time (an emoji is not cut in half).
                service.deleteLastCharFromFocusedField()
            }
            "enter" -> {
                // Best effort: the accessibility API has no key injection, so
                // Enter clicks the focused field or button -- a Search action,
                // a submit button, a "send" affordance.
                service.clickFocusedNode()
            }
        }
    }

    fun handleNav(json: JSONObject) {
        val action = json.optString("action")
        val service = FleetAccessibilityService.activeService.get() ?: return
        when (action) {
            NAV_BACK -> service.performGlobalActionSafe(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
            )
            NAV_HOME -> service.performGlobalActionSafe(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
            )
            NAV_RECENTS -> service.performGlobalActionSafe(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
            )
        }
    }

}
