package com.fleet.dpc

import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.heartbeat.Heartbeat
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Characterizes the current dispatcher without running any real device-policy action. */
class CommandDispatchContractTest {
    private fun hasAcknowledgedWipe(commands: JSONArray, results: JSONArray?): Boolean {
        val method = Heartbeat::class.java.getDeclaredMethod(
            "hasAcknowledgedWipe", JSONArray::class.java, JSONArray::class.java,
        )
        method.isAccessible = true
        return method.invoke(Heartbeat, commands, results) as Boolean
    }

    private fun command(uuid: String, type: String) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)

    private fun result(uuid: String, status: String) = JSONObject()
        .put("command_uuid", uuid).put("status", status)

    @Test
    fun wipeIsScheduledOnlyForAMatchingAcknowledgedUuid() {
        val commands = JSONArray().put(command("a", "lock")).put(command("b", "wipe"))
        assertFalse(hasAcknowledgedWipe(commands, null))
        assertFalse(hasAcknowledgedWipe(commands, JSONArray().put(result("b", "error"))))
        assertFalse(hasAcknowledgedWipe(commands, JSONArray().put(result("a", "acknowledged"))))
        assertFalse(hasAcknowledgedWipe(commands, JSONArray().put(result("unknown", "acknowledged"))))
        assertTrue(hasAcknowledgedWipe(commands, JSONArray()
            .put(result("a", "acknowledged")).put(result("b", "acknowledged"))))
    }

    @Test
    fun anAcknowledgedNonWipeNeverSchedulesAWipe() {
        val commands = JSONArray().put(command("a", "reboot"))
        assertFalse(hasAcknowledgedWipe(commands, JSONArray().put(result("a", "acknowledged"))))
    }

    /** Source guard for facade wiring; CommandDispatcherTest covers the actual loop on the JVM. */
    @Test
    fun sourceKeepsFacadeAndTheExistingErrorBoundary() {
        val file = listOf(
            File("src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
        ).firstOrNull { it.isFile } ?: error("CommandExecutor source not found")
        val source = file.readText()
        val facade = source.substringAfter("fun execute(context: Context, commands: JSONArray): JSONObject {")
            .substringBefore("private fun JSONObject.intOrNull")
        assertTrue(facade.contains("val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE)"))
        assertTrue(facade.contains("executeOne(context, dpm, admin, type, payload, uuid)"))
        assertTrue(facade.contains("}.execute(commands)"))
        assertTrue("unsupported types must still fail in the legacy handler",
            source.contains("else -> error(\"unsupported command type: \$type\")"))
        val dispatcher = listOf(
            File("src/main/java/com/fleet/dpc/feature/commands/CommandDispatcher.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/CommandDispatcher.kt"),
        ).firstOrNull { it.isFile } ?: error("CommandDispatcher source not found")
        val body = dispatcher.readText().substringAfter("fun execute(commands: JSONArray): JSONObject {")
            .substringBefore("companion object")
        assertTrue(body.contains("for (i in 0 until commands.length())"))
        assertTrue(body.contains("commands.optJSONObject(i) ?: continue"))
        assertTrue(body.indexOf("val payload = commandPayload(cmd)") < body.indexOf("try {"))
        assertTrue(body.indexOf("executeLegacy(type, payload, uuid)") < body.indexOf("results.put(result)"))
        assertTrue(body.contains("JSONObject().apply { put(\"command_uuid\", uuid) }"))
        assertTrue(body.contains("result.put(\"status\", \"acknowledged\")"))
        assertTrue(body.contains("result.put(\"status\", \"error\")"))
        assertTrue("ordinary failures retain the legacy error code fallback", body.contains("?: e.javaClass.simpleName"))
        assertTrue("kiosk timing failures have actionable codes", body.contains("KioskCommandTimingException"))
        assertTrue(body.contains("result.put(\"error_message\", e.message ?: \"\")"))
        assertTrue(body.contains("return JSONObject().put(\"results\", results)"))
        assertFalse("there is no device-side deduplication today; do not invent it during extraction",
            body.contains("distinctBy") || body.contains("seenCommandUuids"))
    }

    @Test
    fun sourceKeepsFileResultsBeforeCommandsAndPostsResultsBeforeSchedulingWipe() {
        val file = listOf(File("src/main/java/com/fleet/dpc/feature/heartbeat/Heartbeat.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/heartbeat/Heartbeat.kt")).firstOrNull { it.isFile }
            ?: error("Heartbeat source not found")
        val body = file.readText().substringAfter("fun runOnce(context: Context): Int {")
            .substringBefore("private fun describe(")
        val browse = body.indexOf("CommandExecutor.executeFileRequests(")
        val dispatch = body.indexOf("executeCommands = { CommandExecutor.execute(context, it) }")
        val report = body.indexOf("DpcApi.post(serverUrl, \"/api/v1/fleet/android_dpc/results\"")
        val wipe = body.indexOf("CommandExecutor.scheduleWipe(context)")
        assertTrue("file browsing precedes command execution", browse >= 0 && browse < dispatch)
        assertTrue("runtime callbacks must stay ordered", dispatch < report && report < wipe)
        val flow = body.substringAfter("internal fun reportResults(").substringBefore("private fun describe(")
        assertTrue("acknowledgment is after the result POST", flow.indexOf("postResults(resultBody)") >= 0 &&
            flow.indexOf("postResults(resultBody)") < flow.indexOf("onAcknowledgedWipe()"))
    }

    @Test
    fun sourcePinsNotificationAckBeforeFileWorkAndTheSharedHttpErrorCatch() {
        val file = listOf(File("src/main/java/com/fleet/dpc/feature/heartbeat/Heartbeat.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/heartbeat/Heartbeat.kt")).firstOrNull { it.isFile }
            ?: error("Heartbeat source not found")
        val run = file.readText().substringAfter("fun runOnce(context: Context): Int {")
            .substringBefore("internal fun reportResults(")
        val heartbeatPost = run.indexOf("DpcApi.post(serverUrl, \"/api/v1/fleet/android_dpc/heartbeat\"")
        val notificationAck = run.indexOf("applyNotificationAcks(NotificationMonitor.queue, resp)")
        val fileWork = run.indexOf("CommandExecutor.executeFileRequests(context, resp.optJSONArray(\"file_requests\"))")
        val resultWork = run.indexOf("return reportResults(")
        val resultPost = run.indexOf("DpcApi.post(serverUrl, \"/api/v1/fleet/android_dpc/results\"")
        val commonCatch = run.indexOf("} catch (e: HttpError) {")
        assertTrue("notification ack requires accepted heartbeat and precedes file work",
            heartbeatPost >= 0 && heartbeatPost < notificationAck && notificationAck < fileWork)
        assertTrue("file work precedes result submission and both HTTP calls share the catch",
            fileWork < resultWork && resultWork < resultPost && resultPost < commonCatch)
        val rejection = run.substring(commonCatch)
        assertTrue(rejection.contains("e.code"))
        val gate = rejection.indexOf("if (shouldAutoUnenroll(e,")
        val clear = rejection.indexOf("DpcConfig.clearEnrollment(context)")
        val dispose = rejection.indexOf("HeartbeatScheduler.dispose(context)")
        assertTrue(
            "auto-unenroll must be gated by cryptographically signed shouldAutoUnenroll",
            gate >= 0 && clear > gate && dispose > gate,
        )
        assertTrue(rejection.contains("DpcConfig.recordHeartbeatFailure(context, \"Fleet replied HTTP"))
        assertTrue(rejection.contains("identity retained"))
        // Source ordering is not Android runtime evidence and does not authorize changing enrollment.
    }

    @Test fun queuedFileBatchKeepsInputOrderSkipsInvalidEntriesAndUsesExistingEnvelope() {
        val source = listOf(File("src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt")).first { it.isFile }.readText()
        val body = source.substringAfter("fun executeFileRequests(context: Context, requests: JSONArray?): JSONArray {")
            .substringBefore("fun stopFileChannel()")
        assertTrue(body.contains("if (requests == null || requests.length() == 0) return JSONArray()"))
        assertTrue(body.indexOf("requestRunner ?: FileSessionManager(context.applicationContext, WsClient())") <
            body.indexOf("return QueuedFileRequestBatch.execute(requests, runner::executeFileRequest)"))
        val batch = listOf(File("src/main/java/com/fleet/dpc/feature/filemanagement/QueuedFileRequestBatch.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/filemanagement/QueuedFileRequestBatch.kt"))
            .first { it.isFile }.readText()
        var previous = -1
        for (marker in listOf(
            "requests.optJSONObject(i) ?: continue", "request.optString(\"request_uuid\")",
            "if (uuid.isEmpty()) continue", "answer(request.optString(\"op\"), request.optJSONObject(\"params\") ?: JSONObject())",
            "put(\"request_uuid\", uuid)", "put(\"ok\", response.optBoolean(\"ok\"))",
            "put(\"response\", response.optJSONObject(\"response\") ?: JSONObject.NULL)",
            "put(\"error_message\", response.optString(\"error_message\"))")) {
            val pos = batch.indexOf(marker)
            assertTrue("missing/reordered $marker", pos > previous)
            previous = pos
        }
    }
}
