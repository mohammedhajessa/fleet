package com.fleet.dpc

import com.fleet.dpc.core.network.DpcApi
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.core.network.safeFleetValidationError
import com.fleet.dpc.feature.heartbeat.HeartbeatRequest
import com.fleet.dpc.feature.notifications.NotificationEvent
import com.fleet.dpc.feature.notifications.NotificationQueue
import com.fleet.dpc.feature.notifications.applyNotificationAcks
import com.fleet.dpc.feature.notifications.buildNotificationBatch
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Loopback HTTP only; it does not use an enrolled device or a production server. */
class DpcApiContractTest {
    private fun withServer(status: Int, answer: String, run: (String, AtomicReference<String>) -> Unit) {
        val request = AtomicReference("")
        val server = ServerSocket().apply {
            bind(InetSocketAddress("127.0.0.1", 0))
            soTimeout = 5000
        }
        val worker = Thread {
            server.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                val route = input.readLine().split(' ')
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = input.readLine()
                    if (line.isNullOrEmpty()) break
                    val (name, value) = line.split(':', limit = 2)
                    headers[name.lowercase()] = value.trim()
                }
                val count = headers["content-length"]?.toInt() ?: 0
                val chars = CharArray(count)
                var offset = 0
                while (offset < count) {
                    val read = input.read(chars, offset, count - offset)
                    if (read < 0) error("unexpected EOF in request")
                    offset += read
                }
                request.set("${route[0]}|${route[1]}|${headers["content-type"]}|${String(chars)}")
                val response = answer.toByteArray(StandardCharsets.UTF_8)
                socket.getOutputStream().apply {
                    write("HTTP/1.1 $status Test\r\nContent-Type: application/json\r\n".toByteArray())
                    write("Content-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(response)
                    flush()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            run("http://127.0.0.1:${server.localPort}/", request)
        } finally {
            server.close()
            worker.join(5000)
        }
    }

    @Test
    fun resultPostUsesVersionedRouteJsonEnvelopeAndServerReply() {
        withServer(200, """{"ok":true}""") { url, observed ->
            val body = JSONObject().put("device_identifier", "device-1")
                .put("results", org.json.JSONArray().put(JSONObject()
                    .put("command_uuid", "same-uuid").put("status", "acknowledged")))
            assertTrue(DpcApi.post(url, "/api/v1/fleet/android_dpc/results", body).getBoolean("ok"))
            val pieces = observed.get().split('|', limit = 4)
            assertEquals("POST", pieces[0])
            assertEquals("/api/v1/fleet/android_dpc/results", pieces[1])
            assertTrue(pieces[2].startsWith("application/json"))
            assertEquals("device-1", JSONObject(pieces[3]).getString("device_identifier"))
            assertEquals("same-uuid", JSONObject(pieces[3]).getJSONArray("results")
                .getJSONObject(0).getString("command_uuid"))
        }
    }

    @Test
    fun nonSuccessJsonErrorRetainsStatusWithoutEchoingTheResponse() {
        withServer(403, """{"error":"fixture response marker"}""") { url, _ ->
            val failure = assertThrows(HttpError::class.java) {
                DpcApi.post(url, "/api/v1/fleet/android_dpc/results", JSONObject())
            }
            assertEquals(403, failure.code)
            assertEquals("Fleet replied HTTP 403", failure.message)
        }
    }

    @Test
    fun fleet400IncludesOnlyRejectedJsonFieldPathNeverResponseOrSubmittedValues() {
        // Fleet's live decoder returns this shape for a known-field type mismatch.
        val reply = """{"message":"Bad request","errors":[{"name":"base","reason":"json: cannot unmarshal JSON string into Go int within \"/os_info/api_level\"; supplied=private-device-value"}],"uuid":"test-correlation"}"""
        withServer(400, reply) { url, observed ->
            val failure = assertThrows(HttpError::class.java) {
                DpcApi.post(url, "/api/v1/fleet/android_dpc/heartbeat", JSONObject()
                    .put("device_identifier", "private-device-value")
                    .put("secret", "never-print-secret")
                    .put("os_info", JSONObject().put("api_level", "invalid")))
            }
            assertEquals(400, failure.code)
            assertEquals("Fleet rejected JSON field /os_info/api_level (HTTP 400)", failure.message)
            assertTrue(!failure.message.orEmpty().contains("private-device-value"))
            assertTrue(!failure.message.orEmpty().contains("never-print-secret"))
            assertTrue(observed.get().contains("/api/v1/fleet/android_dpc/heartbeat"))
        }
    }

    @Test
    fun fleet400WithoutSafeFieldPathCannotExposeResponseContent() {
        val reply = JSONObject().put("message", "Bad request")
            .put("errors", org.json.JSONArray().put(JSONObject().put("reason", "bad secret: private-value")))
        assertEquals("Fleet rejected request body (HTTP 400)", safeFleetValidationError(reply, 400))
        assertEquals(null, safeFleetValidationError(JSONObject().put("message", "upstream error"), 400))
    }

    @Test
    fun olderFleetResponseCanDeliverCommandsWithoutFalselyAcknowledgingNotifications() {
        // The running September server accepts the extra JSON keys but does not
        // persist capabilities/notifications or send notification acknowledgements.
        val queue = NotificationQueue().apply {
            add(NotificationEvent("event-1", "key-1", "example.test", "Example", "title", "body", 1L, false))
        }
        withServer(200, """{"commands":[{"command_uuid":"cmd-1","command_type":"inventory"}],"heartbeat_interval_seconds":15}""") { url, observed ->
            val body = HeartbeatRequest.build("device", "secret", "1.0.99",
                osInfo = { JSONObject().put("api_level", 34) },
                hardwareInfo = { JSONObject().put("manufacturer", "Example") },
                appInventory = { JSONObject().put("apps", JSONArray()) },
                capabilities = { JSONObject().put("device_owner", true) },
                notifications = { buildNotificationBatch(queue) })
            val response = DpcApi.post(url, "/api/v1/fleet/android_dpc/heartbeat", body)
            val sent = JSONObject(observed.get().split('|', limit = 4)[3])
            assertEquals(setOf("device_identifier", "secret", "dpc_version", "os_info",
                "hardware_info", "app_inventory", "capabilities", "notifications"),
                sent.keys().asSequence().toSet())
            assertEquals("cmd-1", response.getJSONArray("commands").getJSONObject(0).getString("command_uuid"))
            assertEquals(15, response.getInt("heartbeat_interval_seconds"))
            assertEquals(0, applyNotificationAcks(queue, response))
            assertEquals("event-1", queue.peek(1).single().eventId)
        }
    }

    @Test
    fun emptySuccessResponseIsAnEmptyJsonObject() {
        withServer(200, " ") { url, _ ->
            assertEquals(0, DpcApi.post(url, "/api/v1/fleet/android_dpc/results", JSONObject()).length())
        }
    }

    @Test
    fun nonJsonHeartbeatSuccessCannotDeliverCommandsToCaller() {
        // Simulates only the response *shape* seen in the operator report, not its origin.
        withServer(200, "The upstream did not return JSON") { url, observed ->
            assertThrows(JSONException::class.java) {
                DpcApi.post(url, "/api/v1/fleet/android_dpc/heartbeat", JSONObject())
            }
            assertEquals("/api/v1/fleet/android_dpc/heartbeat", observed.get().split('|')[1])
        }
    }

    @Test
    fun nonJsonHttpErrorPreservesItsStatusWithoutEchoingTheBody() {
        // A proxy may answer HTML; the status must survive without leaking its body.
        withServer(503, "The upstream did not return JSON") { url, _ ->
            val failure = assertThrows(HttpError::class.java) {
                DpcApi.post(url, "/api/v1/fleet/android_dpc/heartbeat", JSONObject())
            }
            assertEquals(503, failure.code)
            assertEquals("Fleet replied HTTP 503", failure.message)
        }
    }
}
