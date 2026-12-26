package com.fleet.dpc

import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.filemanagement.FileSessionManager
import com.fleet.dpc.feature.remotecontrol.RemoteSessionManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source guards only: Android sockets, Context, SQLite and thread timing need runtime tests. */
class SessionOwnershipContractTest {
    private fun source(name: String): String {
        val owner = when (name) {
            "CommandExecutor" -> "commands"
            "FileSessionManager" -> "filemanagement"
            "RemoteSessionManager" -> "remotecontrol"
            else -> error("unexpected session owner $name")
        }
        return listOf(
            File("src/main/java/com/fleet/dpc/feature/$owner/$name.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/$owner/$name.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("missing $name source")
    }

    @Test
    fun screenReplacementDoesNotOwnTheStandingFileChannel() {
        val commands = source("CommandExecutor")
        val start = commands.substringAfter("private fun startRemoteSession(")
            .substringBefore("fun ensureFileChannel(")
        val stop = commands.substringAfter("private fun stopRemoteSession(")
            .substringBefore("// The file channel is intentionally left running.")
        val channel = commands.substringAfter("fun ensureFileChannel(")
            .substringBefore("private fun applyConfigUpdate(")
        assertTrue(start.contains("stopRemoteSession(context, JSONObject())"))
        assertTrue(start.contains("activeRemoteSession = manager"))
        assertTrue(stop.contains("activeRemoteSession?.stop()"))
        assertTrue(stop.contains("activeRemoteSession = null"))
        assertTrue("ending a screen session must not close the standing file socket",
            !stop.contains("stopFileChannel()") && !stop.contains("activeFileSession?.stop()"))
        assertTrue(channel.contains("running.isOpen(gatewayBaseURL)"))
        assertTrue(channel.contains("activeFileSession?.stop()"))
        assertTrue(channel.contains("manager.start(gatewayBaseURL)"))
        assertEquals("/remote/ws/files/device", FileSessionManager.FILE_DEVICE_PATH)
    }

    @Test
    fun fileChannelReusesIdentityOnReconnectAndShutsDownItsResources() {
        val file = source("FileSessionManager")
        val connect = file.substringAfter("private fun connectNow() {").substringBefore("fun isOpen(")
        val stop = file.substringAfter("fun stop() {").substringBefore("override fun onStateChanged(")
        val closed = file.substringAfter("override fun onClosed(").substringBefore("private fun reply(")
        assertTrue(connect.contains("mapOf(\"device_identifier\" to deviceIdentifier)"))
        assertTrue(connect.contains("token,"))
        assertTrue("retry only while file channel owns the socket", closed.contains("if (!running.get()) return"))
        assertTrue(
            "capped exponential retry",
            closed.contains("val attempt = reconnectAttempt++") &&
                closed.contains("min(30L, 1L shl min(attempt, 5))"),
        )
        assertTrue("reconnect reuses both credentials", closed.contains("if (running.get()) connectNow()"))
        for (release in listOf("transport.disconnect()", "metadataExecutor.shutdownNow()",
            "transferExecutor.shutdownNow()", "scheduler.shutdownNow()", "directoryIndex.close()")) {
            assertTrue("missing release: $release", stop.contains(release))
        }
    }

    @Test fun liveFileSuccessAndErrorEnvelopesStayAtTheSocketBoundary() {
        val src = source("FileSessionManager")
        val reply = src.substringAfter("private fun reply(requestId: String, type: String, payload: JSONObject) {")
            .substringBefore("fun executeFileRequest(")
        assertTrue(reply.contains("send(FileLiveResponse.success(requestId, type, payload))"))
        val envelope = listOf(File("src/main/java/com/fleet/dpc/feature/filemanagement/FileLiveResponse.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/filemanagement/FileLiveResponse.kt"))
            .first { it.isFile }.readText()
        var previous = -1
        for (field in listOf("put(\"type\", type)", "put(\"request_id\", requestId)",
            "put(\"ok\", true)", "payload.keys().forEach { key -> envelope.put(key, payload.get(key)) }")) {
            val pos = envelope.indexOf(field)
            assertTrue("missing/reordered $field", pos > previous)
            previous = pos
        }
        val error = src.substringAfter("private fun sendError(requestId: String, message: String) {")
            .substringBefore("private fun send(json: JSONObject)")
        assertTrue(error.contains("send(FileLiveResponse.error(requestId, message))"))
        for (field in listOf("put(\"type\", \"files.error\")", "put(\"request_id\", requestId)",
            "put(\"ok\", false)", "put(\"error\", message)")) assertTrue(envelope.contains(field))
    }

    @Test
    fun remoteReconnectIsCappedAndControlAcksCorrelateWithSequenceNumber() {
        val remote = source("RemoteSessionManager")
        val retry = remote.substringAfter("private fun scheduleReconnect() {")
        assertEquals(1000L, RemoteSessionManager.INITIAL_RECONNECT_DELAY_MS)
        assertEquals(30000L, RemoteSessionManager.MAX_RECONNECT_DELAY_MS)
        assertEquals(10, RemoteSessionManager.MAX_RECONNECT_ATTEMPTS)
        assertTrue(retry.contains("if (!running.get()) return"))
        assertTrue(retry.contains("if (attempts > MAX_RECONNECT_ATTEMPTS)"))
        assertTrue(retry.contains("sendError(\"reconnect_failed\", \"max attempts reached\")"))
        assertTrue(retry.contains(".coerceAtMost(MAX_RECONNECT_DELAY_MS)"))
        val connected = remote.substringAfter("RemoteTransport.State.CONNECTED -> {")
            .substringBefore("RemoteTransport.State.FAILED -> {")
        assertTrue(connected.contains("reconnectAttempts.set(0)"))
        assertTrue(connected.contains("inputController.resetInputState()"))
        assertTrue(remote.contains("MSG_NAV -> inputController.handleNav(json)"))
        val ack = remote.substringAfter("private fun sendAck(").substringBefore("private fun sendState(")
        assertTrue(ack.contains("transport.sendText(RemoteSessionMessages.ack(seq, accepted, reason).toString())"))
        assertTrue(remote.contains("sendAck(seq, false, \"stale_frame\")"))
        assertTrue(remote.contains("sendAck(seq, true, null)"))
    }

    @Test
    fun remoteOutboundJsonFieldsRemainInTheExistingOrder() {
        val remote = source("RemoteSessionManager")
        val outgoing = listOf(
            File("src/main/java/com/fleet/dpc/feature/remotecontrol/RemoteSessionMessages.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/remotecontrol/RemoteSessionMessages.kt"),
        ).first { it.isFile }.readText()
        var previous = -1
        for (field in listOf("put(\"type\", \"ack\")", "put(\"seq\", seq)",
            "put(\"accepted\", accepted)", "put(\"type\", \"metrics\")",
            "put(\"capture_frames\", value.captureFrames)",
            "put(\"capture_dropped\", value.captureDropped)",
            "put(\"max_frame_ms\", value.maxFrameMs)",
            "put(\"sum_frame_ms\", value.sumFrameMs)",
            "put(\"input_events\", value.inputEvents)",
            "put(\"max_input_ms\", value.maxInputMs)",
            "put(\"sum_input_ms\", value.sumInputMs)",
            "put(\"type\", \"error\")", "put(\"code\", code)", "put(\"message\", message)")) {
            val position = outgoing.indexOf(field)
            assertTrue("missing/reordered $field", position > previous)
            previous = position
        }
        assertTrue(remote.contains("transport.sendText(RemoteSessionMessages.pong(t).toString())"))
        assertTrue(remote.contains("transport.sendText(RemoteSessionMessages.state(state).toString())"))
        assertTrue(remote.contains("transport.sendText(RemoteSessionMessages.metrics("))
        assertTrue(remote.contains("transport.sendText(RemoteSessionMessages.error(code, message).toString())"))
    }
}
