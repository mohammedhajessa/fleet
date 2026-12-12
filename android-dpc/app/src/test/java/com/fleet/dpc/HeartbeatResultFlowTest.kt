package com.fleet.dpc

import com.fleet.dpc.core.network.DpcApi
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.heartbeat.Heartbeat
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests the production sequence called by runOnce, not Android DPM or its outer exception handler. */
class HeartbeatResultFlowTest {
    @Test fun requestAssemblyReadsInventoryAndNotificationsInItsCurrentOrder() {
        val source = listOf(File("src/main/java/com/fleet/dpc/feature/heartbeat/Heartbeat.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/heartbeat/Heartbeat.kt")).first { it.isFile }.readText()
        val body = source.substringAfter("fun runOnce(context: Context): Int {").substringBefore("val resp = DpcApi.post(")
        assertTrue(body.contains("val body = HeartbeatRequest.build("))
        val request = listOf(File("src/main/java/com/fleet/dpc/feature/heartbeat/HeartbeatRequest.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/heartbeat/HeartbeatRequest.kt"))
            .first { it.isFile }.readText()
        var previous = -1
        for (field in listOf("put(\"device_identifier\", deviceId)", "put(\"secret\", secret)",
            "put(\"dpc_version\", version)", "put(\"os_info\", osInfo())",
            "put(\"hardware_info\", hardwareInfo())", "put(\"app_inventory\", appInventory())",
            "put(\"capabilities\", capabilities())", "put(\"notifications\", notifications())")) {
            val pos = request.indexOf(field)
            assertTrue("missing/reordered $field", pos > previous)
            previous = pos
        }
        assertTrue(body.indexOf("HeartbeatRequest.build(") < body.indexOf("buildNotificationBatch(NotificationMonitor.queue)"))
    }
    private fun command(uuid: String, type: String, payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    private fun report(
        commands: JSONArray?,
        files: JSONArray = JSONArray(),
        dispatch: (JSONArray) -> JSONObject,
        post: (JSONObject) -> Unit,
        wipe: () -> Unit = { error("unexpected wipe scheduling") },
    ): Int = Heartbeat.reportResults(commands, files, "test-device", "test-secret", dispatch, post, wipe)

    /** Real DpcApi result POST serialization over localhost, without Android or a real Fleet server. */
    private class ResultsServer(private val codes: List<Int>) : AutoCloseable {
        private val server = ServerSocket().apply {
            bind(InetSocketAddress("127.0.0.1", 0))
            soTimeout = 5000
        }
        val url = "http://127.0.0.1:${server.localPort}/"
        val bodies = mutableListOf<JSONObject>()
        private val failure = AtomicReference<Throwable>()
        private val worker = Thread {
            try {
                codes.forEach { code ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = socket.getInputStream()
                        fun line(): String {
                            val bytes = ArrayList<Byte>()
                            while (true) {
                                val next = input.read()
                                if (next < 0) error("unexpected EOF")
                                if (next == '\n'.code) break
                                if (next != '\r'.code) bytes.add(next.toByte())
                            }
                            return String(bytes.toByteArray(), StandardCharsets.US_ASCII)
                        }
                        assertEquals("POST /api/v1/fleet/android_dpc/results HTTP/1.1", line())
                        var length = -1
                        while (true) {
                            val header = line()
                            if (header.isEmpty()) break
                            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                                length = header.substringAfter(':').trim().toInt()
                            }
                        }
                        check(length >= 0)
                        bodies.add(JSONObject(String(input.readNBytes(length), StandardCharsets.UTF_8)))
                        val body = if (code == 200) "{\"ok\":true}" else "{\"error\":\"try again\"}"
                        val bytes = body.toByteArray(StandardCharsets.UTF_8)
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 $code Test\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                            flush()
                        }
                    }
                }
            } catch (e: Throwable) {
                failure.set(e)
            }
        }.apply { isDaemon = true; start() }

        fun post(body: JSONObject) {
            DpcApi.post(url, "/api/v1/fleet/android_dpc/results", body)
        }

        override fun close() {
            server.close()
            worker.join(5000)
            failure.get()?.let { throw AssertionError("loopback server failed", it) }
        }
    }

    @Test fun orderedCommandAndFileResultsShareOneWirePostAfterExecution() {
        ResultsServer(listOf(200)).use { server ->
            val events = mutableListOf<String>()
            val dispatcher = CommandDispatcher { type, _, uuid ->
                events.add("executed:$uuid")
                if (type == "unknown") error("unsupported command type: $type")
            }
            val commands = JSONArray().put(command("first", "inventory"))
                .put(command("middle", "unknown"))
                .put(command("last", "inventory"))
            val fileResults = JSONArray().put(JSONObject().put("request_uuid", "browse")
                .put("ok", true).put("response", JSONObject().put("roots", JSONArray())))
            assertEquals(4, report(commands, fileResults, dispatcher::execute, {
                events.add("post")
                server.post(it)
            }))
            assertEquals(listOf("executed:middle", "post"), events)
            val body = server.bodies.single()
            assertEquals(setOf("device_identifier", "secret", "results", "file_results"),
                body.keys().asSequence().toSet())
            assertEquals("test-device", body.getString("device_identifier"))
            assertEquals("test-secret", body.getString("secret"))
            assertEquals("browse", body.getJSONArray("file_results").getJSONObject(0).getString("request_uuid"))
            val results = body.getJSONArray("results")
            assertEquals(listOf("first", "middle", "last"), (0 until results.length()).map {
                results.getJSONObject(it).getString("command_uuid")
            })
            assertEquals(listOf("acknowledged", "error", "acknowledged"), (0 until results.length()).map {
                results.getJSONObject(it).getString("status")
            })
            assertEquals("IllegalStateException", results.getJSONObject(1).getString("error_code"))
            assertEquals("unsupported command type: unknown", results.getJSONObject(1).getString("error_message"))
            assertFalse(results.getJSONObject(0).has("error_code"))
        }
    }

    @Test fun failedResultPostDoesNotRetryLocallyOrSuppressRedeliveryOnNextCycle() {
        ResultsServer(listOf(500, 200)).use { server ->
            val calls = mutableListOf<String>()
            val dispatcher = CommandDispatcher { _, _, uuid -> calls.add(uuid) }
            val commands = JSONArray().put(command("same", "legacy"))
                .put(command("same", "legacy"))
            assertEquals(500, assertThrows(HttpError::class.java) {
                report(commands, dispatch = dispatcher::execute, post = server::post)
            }.code)
            assertEquals(1, server.bodies.size) // no local result retry
            assertEquals(2, report(commands, dispatch = dispatcher::execute, post = server::post))
            assertEquals(listOf("same", "same", "same", "same"), calls)
            assertEquals(2, server.bodies.size)
            assertEquals(server.bodies[0].toString(), server.bodies[1].toString())
        }
    }

    @Test fun emptyResponseSkipsDispatchAndResultPostButFileOnlyWorkPosts() {
        val bodies = mutableListOf<JSONObject>()
        val noCommands: (JSONArray) -> JSONObject = { error("unexpected command") }
        assertEquals(0, report(null, dispatch = noCommands, post = bodies::add))
        assertEquals(0, report(JSONArray(), dispatch = noCommands, post = bodies::add))
        assertTrue(bodies.isEmpty())
        val files = JSONArray().put(JSONObject().put("request_uuid", "browse").put("ok", false))
        assertEquals(1, report(JSONArray(), files, noCommands, bodies::add))
        assertEquals(1, bodies.size)
        assertFalse(bodies.single().has("results"))
        assertEquals(1, bodies.single().getJSONArray("file_results").length())
        assertEquals(1, report(JSONArray().put(false), dispatch = CommandDispatcher { _, _, _ -> }.let { it::execute },
            post = bodies::add))
        assertEquals(2, bodies.size)
        assertEquals(0, bodies.last().getJSONArray("results").length())
    }

    @Test fun malformedPayloadAbortsBeforePostEvenWhenFileWorkAlreadyFinished() {
        val posts = mutableListOf<JSONObject>()
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { _, _, uuid -> calls.add(uuid) }
        val commands = JSONArray().put(command("first", "legacy"))
            .put(command("bad", "inventory", "{invalid"))
            .put(command("last", "legacy"))
        assertThrows(JSONException::class.java) {
            report(commands, JSONArray().put(JSONObject().put("request_uuid", "completed")),
                dispatcher::execute, posts::add)
        }
        assertEquals(listOf("first"), calls)
        assertTrue(posts.isEmpty()) // existing gap: completed file result is not posted
    }

    @Test fun repeatedInventoryIsAcknowledgedTwiceWithoutLegacySideEffects() {
        val posts = mutableListOf<JSONObject>()
        val dispatcher = CommandDispatcher { _, _, _ -> error("unexpected legacy action") }
        val commands = JSONArray().put(command("same", "inventory"))
            .put(command("same", "inventory"))
        assertEquals(2, report(commands, dispatch = dispatcher::execute, post = posts::add))
        val results = posts.single().getJSONArray("results")
        assertEquals(2, results.length())
        for (i in 0 until results.length()) {
            assertEquals("same", results.getJSONObject(i).getString("command_uuid"))
            assertEquals("acknowledged", results.getJSONObject(i).getString("status"))
        }
        // No local deduplication is promised for any stateful legacy command.
    }

    @Test fun timeoutAtResultsPostPropagatesWithoutRetryOrWipe() {
        val events = mutableListOf<String>()
        val commands = JSONArray().put(command("wipe-1", "wipe"))
        val fakeDispatch: (JSONArray) -> JSONObject = {
            events.add("execute")
            JSONObject().put("results", JSONArray().put(JSONObject()
                .put("command_uuid", "wipe-1").put("status", "acknowledged")))
        }
        assertThrows(SocketTimeoutException::class.java) {
            report(commands, dispatch = fakeDispatch, post = {
                events.add("post")
                throw SocketTimeoutException("simulated result POST timeout")
            }, wipe = { events.add("wipe") })
        }
        assertEquals(listOf("execute", "post"), events)
        assertEquals(1, report(commands, dispatch = fakeDispatch, post = { events.add("post") },
            wipe = { events.add("wipe") }))
        assertEquals(listOf("execute", "post", "execute", "post", "wipe"), events)
        // Neither test calls the real wipe handler or changes device policy.
    }

    @Test fun rejectedResultPostPropagatesTheStatusWithoutSchedulingWipe() {
        ResultsServer(listOf(403)).use { server ->
            val commands = JSONArray().put(command("wipe-1", "wipe"))
            val fakeDispatch: (JSONArray) -> JSONObject = {
                JSONObject().put("results", JSONArray().put(JSONObject()
                    .put("command_uuid", "wipe-1").put("status", "acknowledged")))
            }
            assertEquals(403, assertThrows(HttpError::class.java) {
                report(commands, dispatch = fakeDispatch, post = server::post)
            }.code)
            assertEquals(1, server.bodies.size)
            // runOnce catches this status separately; the JVM helper does not exercise clearEnrollment.
        }
    }

    @Test fun timeoutDiagnosticUsesOnlyTheErrorTypeNotAUrlFromTheException() {
        val method = Heartbeat::class.java.getDeclaredMethod("describe", Throwable::class.java)
            .apply { isAccessible = true }
        val description = method.invoke(Heartbeat, SocketTimeoutException("https://example.invalid/private-token"))
        assertEquals("the connection to Fleet timed out", description)
    }
}
