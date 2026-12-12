package com.fleet.dpc.feature.commands

import com.fleet.dpc.core.network.DpcApi
import com.fleet.dpc.core.network.HttpError
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Simulates two deliveries and two result POSTs; not a device heartbeat or server-storage test. */
class CommandResultRetryTest {
    @Test
    fun failedResultPostDoesNotDeduplicateRedeliveredBatch() {
        val bodies = mutableListOf<JSONObject>()
        val serverFailure = AtomicReference<Throwable>()
        val server = ServerSocket().apply {
            bind(InetSocketAddress("127.0.0.1", 0))
            soTimeout = 5000
        }
        val worker = Thread {
            try {
                repeat(2) { attempt ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                        assertEquals("POST /api/v1/fleet/android_dpc/results HTTP/1.1", input.readLine())
                        var length = 0
                        while (true) {
                            val header = input.readLine()
                            if (header.isNullOrEmpty()) break
                            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                                length = header.substringAfter(':').trim().toInt()
                            }
                        }
                        val chars = CharArray(length)
                        var offset = 0
                        while (offset < length) {
                            val read = input.read(chars, offset, length - offset)
                            if (read < 0) error("unexpected EOF")
                            offset += read
                        }
                        synchronized(bodies) { bodies.add(JSONObject(String(chars))) }
                        val response = if (attempt == 0) "{\"error\":\"try again\"}" else "{\"ok\":true}"
                        val bytes = response.toByteArray(StandardCharsets.UTF_8)
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 ${if (attempt == 0) 500 else 200} Test\r\n".toByteArray())
                            write("Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                            flush()
                        }
                    }
                }
            } catch (e: Throwable) {
                serverFailure.set(e)
            }
        }.apply { isDaemon = true; start() }

        try {
            val calls = mutableListOf<String>()
            val dispatcher = CommandDispatcher { _, _, uuid -> calls.add(uuid) }
            val commands = JSONArray().put(JSONObject()
                .put("command_uuid", "repeated").put("command_type", "lock"))
            val url = "http://127.0.0.1:${server.localPort}/"
            repeat(2) { attempt ->
                val result = dispatcher.execute(commands).getJSONArray("results")
                val post = { DpcApi.post(url, "/api/v1/fleet/android_dpc/results",
                    JSONObject().put("device_identifier", "device-1").put("results", result)) }
                if (attempt == 0) assertEquals(500, assertThrows(HttpError::class.java) { post() }.code)
                else assertEquals(true, post().getBoolean("ok"))
            }
            assertEquals(listOf("repeated", "repeated"), calls)
            synchronized(bodies) {
                assertEquals(2, bodies.size)
                assertEquals(bodies[0].toString(), bodies[1].toString())
                assertEquals("acknowledged", bodies[1].getJSONArray("results")
                    .getJSONObject(0).getString("status"))
            }
        } finally {
            server.close()
            worker.join(5000)
        }
        serverFailure.get()?.let { throw AssertionError("loopback server failed", it) }
    }
}
