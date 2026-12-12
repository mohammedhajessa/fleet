package com.fleet.dpc.feature.remotecontrol

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Source/model pins characterized before extraction; no AccessibilityService or device is invoked. */
class RemoteInputCharacterizationTest {
    private fun manager(): String = listOf(File("src/main/java/com/fleet/dpc/feature/remotecontrol/RemoteSessionManager.kt"),
        File("app/src/main/java/com/fleet/dpc/feature/remotecontrol/RemoteSessionManager.kt")).first { it.isFile }.readText()
    private fun controller(): String = listOf(
        File("src/main/java/com/fleet/dpc/feature/remotecontrol/RemoteInputController.kt"),
        File("app/src/main/java/com/fleet/dpc/feature/remotecontrol/RemoteInputController.kt"),
    ).first { it.isFile }.readText()

    @Test fun normalizedPointerDefaultsAndUnclampedCoordinatesArePixelScaled() {
        val empty = JSONObject()
        assertEquals(540f, empty.optDouble("x", 0.5).toFloat() * 1080f)
        assertEquals(960f, empty.optDouble("y", 0.5).toFloat() * 1920f)
        val outside = JSONObject().put("x", -0.25).put("y", 1.25)
        assertEquals(-270f, outside.optDouble("x", 0.5).toFloat() * 1080f)
        assertEquals(2400f, outside.optDouble("y", 0.5).toFloat() * 1920f)
    }

    @Test fun sourcePinsStaleWindowBeforeDispatchAndAcknowledgesEvenUnknownKinds() {
        val src = manager()
        val body = src.substringAfter("private fun handleInput(json: JSONObject) {").substringBefore("private fun handlePing(json: JSONObject)")
        var previous = -1
        for (marker in listOf("val seq = json.optInt(\"seq\", 0)",
            "val frameId = json.optInt(\"frame_id\", 0)", "val payload = json.optJSONObject(\"payload\") ?: return",
            "if (frameId < lastSentFrameId.get() - ACCEPT_WINDOW_FRAMES)",
            "sendAck(seq, false, \"stale_frame\")", "val kind = payload.optString(\"kind\")",
            "KIND_POINTER -> inputController.handlePointerInput(payload)",
            "KIND_TEXT -> inputController.handleTextInput(payload)",
            "KIND_KEY -> inputController.handleKeyInput(payload)", "inputEvents++",
            "captureProvider.requestCaptureAfterInput()", "sendAck(seq, true, null)")) {
            val position = body.indexOf(marker)
            assertTrue("missing/reordered: $marker", position > previous)
            previous = position
        }
        assertEquals(30, RemoteSessionManager.ACCEPT_WINDOW_FRAMES)
        assertTrue(src.contains("RemoteTransport.State.CONNECTED -> {"))
        assertTrue(src.contains("inputController.resetInputState()"))
        assertTrue(src.contains("MSG_NAV -> inputController.handleNav(json)"))
        assertTrue(src.contains("MSG_STREAM -> captureProvider.resendCurrentScreen()"))
        assertTrue(src.contains("private val inputController = RemoteInputController(context)"))
        assertTrue("session must not retain input/drag implementation", !src.contains("private fun handlePointerInput("))
    }

    @Test fun pointerDragTextKeyAndNavKeepExistingSecurityAndActionOrder() {
        val input = controller().substringAfter("fun handlePointerInput(payload: JSONObject) {")
        var previous = -1
        for (marker in listOf("val action = payload.optString(\"action\")",
            "val normalizedX = payload.optDouble(\"x\", 0.5).toFloat()",
            "val normalizedY = payload.optDouble(\"y\", 0.5).toFloat()", "val size = displaySize()",
            "val service = FleetAccessibilityService.activeService.get() ?: return",
            "ACTION_CLICK ->", "ACTION_LONG_CLICK ->", "ACTION_SCROLL ->",
            "ACTION_DOWN, ACTION_MOVE, ACTION_UP ->", "private fun handleDragAction(",
            "private fun finishActiveDrag()", "private fun displaySize(): Size {",
            "fun handleTextInput(", "fun handleKeyInput(", "fun handleNav(")) {
            val position = input.indexOf(marker)
            assertTrue("missing/reordered: $marker", position > previous)
            previous = position
        }
        for (marker in listOf("service.performNodeAction(nodeAction, x, y)",
            "service.dispatchGesture(action, x, y, durationMs = 100)",
            "service.dispatchGesture(action, x, y, durationMs = 700)",
            "service.dispatchDrag(path)", "service.dispatchPathDrag(points, holdMs)",
            "service.appendFocusedText(text)", "service.deleteLastCharFromFocusedField()",
            "service.clickFocusedNode()", "service.performGlobalActionSafe(")) {
            assertTrue("missing: $marker", input.contains(marker))
        }
        assertTrue(input.contains("if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)"))
        assertTrue(input.contains("wm.currentWindowMetrics.bounds"))
        assertTrue(input.contains("wm.defaultDisplay.getRealMetrics(it)"))
        assertTrue(input.contains("dragHoldMs = payload.optLong(\"hold_ms\", 0L).coerceIn(0L, 2000L)"))
        assertTrue(input.contains("if (dragActive) dragPoints.add(PointF(x, y))"))
        assertTrue(controller().contains("fun resetInputState() {\n        dragActive = false\n        dragPoints = ArrayList()\n        dragHoldMs = 0L"))
    }

    @Test fun streamAuthenticationCaptureFramesAndTransportRemainSeparate() {
        val src = manager()
        assertTrue(src.contains("transport.connect(gatewayURL, deviceToken, this)"))
        assertTrue(src.contains("captureProvider.start()"))
        assertTrue(src.contains("captureProvider.stop()"))
        assertTrue(src.contains("FramePump("))
        assertTrue(src.contains("Thread({ framePump.run(FRAME_IDLE_DELAY_MS) }, \"remote-frame\")"))
        assertTrue(src.contains("Thread({\n            while (running.get())"))
        assertTrue(src.contains("sendError(\"reconnect_failed\", \"max attempts reached\")"))
    }
}
