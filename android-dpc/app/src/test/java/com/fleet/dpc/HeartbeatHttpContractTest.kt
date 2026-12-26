package com.fleet.dpc

import com.fleet.dpc.core.network.HeartbeatHttp
import com.fleet.dpc.core.network.DeviceRequestSigner
import com.fleet.dpc.core.network.HttpError
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Loopback HTTP only; it does not use an enrolled device or a production server. */
class HeartbeatHttpContractTest {
    private fun withServer(status: Int, answer: String, run: (String, AtomicReference<String>) -> Unit) {
        val request = AtomicReference("")
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)); soTimeout = 5000 }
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
                request.set("${route[0]}|${route[1]}|${headers["content-type"]}")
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
    fun onlyHeartbeatAndResultCallsUseTheBoundedControlClient() {
        assertTrue(HeartbeatHttp.handles("/api/v1/fleet/android_dpc/heartbeat"))
        assertTrue(HeartbeatHttp.handles("/api/v1/fleet/android_dpc/results"))
        assertFalse(HeartbeatHttp.handles("/api/v1/fleet/android_dpc/catalog"))
        assertFalse(HeartbeatHttp.handles("/api/v1/fleet/android_dpc/enroll"))
    }

    @Test
    fun signedControlCallsRequireTlsAndRejectLegacyCredentialFields() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val signer = DeviceRequestSigner(pair.private, pair.public)
        val path = "/api/v1/fleet/android_dpc/heartbeat"
        val client = HeartbeatHttp()
        assertThrows(IllegalArgumentException::class.java) {
            client.post("http://127.0.0.1:1", path, JSONObject(), signer)
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.post("https://127.0.0.1:1", path, JSONObject().put("secret", "fixture"), signer)
        }
    }

    @Test
    fun rejectedReportKeepsTheHttpStatusWithoutEchoingAProxyBody() {
        withServer(403, "<html>gateway forbidden</html>") { url, _ ->
            val failure = assertThrows(HttpError::class.java) {
                HeartbeatHttp().post(url, "/api/v1/fleet/android_dpc/heartbeat", JSONObject())
            }
            assertEquals(403, failure.code)
            assertEquals("Fleet replied HTTP 403", failure.message)
        }
    }

    @Test
    fun successfulReportAndResultSubmissionUseJsonAndTheExactRoute() {
        withServer(200, """{"heartbeat_interval_seconds":5}""") { url, observed ->
            val response = HeartbeatHttp().post(
                url,
                "/api/v1/fleet/android_dpc/heartbeat",
                JSONObject().put("device_identifier", "device-1"),
            )
            assertEquals(5, response.getInt("heartbeat_interval_seconds"))
            val pieces = observed.get().split('|', limit = 3)
            assertEquals("POST", pieces[0])
            assertEquals("/api/v1/fleet/android_dpc/heartbeat", pieces[1])
            assertTrue(pieces[2].startsWith("application/json"))
        }
        withServer(200, """{"ok":true}""") { url, observed ->
            val response = HeartbeatHttp().post(url, "/api/v1/fleet/android_dpc/results", JSONObject())
            assertTrue(response.getBoolean("ok"))
            val pieces = observed.get().split('|', limit = 3)
            assertEquals("POST", pieces[0])
            assertEquals("/api/v1/fleet/android_dpc/results", pieces[1])
            assertTrue(pieces[2].startsWith("application/json"))
        }
    }

    @Test
    fun nonJsonSuccessCannotSilentlyDeliverCommands() {
        withServer(200, "The upstream did not return JSON") { url, _ ->
            assertThrows(org.json.JSONException::class.java) {
                HeartbeatHttp().post(url, "/api/v1/fleet/android_dpc/heartbeat", JSONObject())
            }
        }
    }

    @Test
    fun signedGetUsesCanonicalGetComponentsAndRequiresHttps() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val signer = DeviceRequestSigner(pair.private, pair.public)
        for (path in listOf(HeartbeatHttp.CATALOG, HeartbeatHttp.COMMANDS_PENDING)) {
            val headers = signer.signGetHeaders(okhttp3.HttpUrl.Companion.run { "https://dpc.example$path".toHttpUrl() })
            assertTrue(headers["Signature-Input"].orEmpty().startsWith("""dpc=("@method" "@authority" "@path" "@query");created="""))
            assertTrue(headers["Signature"].orEmpty().startsWith("dpc=:"))
            assertFalse(headers.containsKey("Content-Digest"))
            assertThrows(IllegalArgumentException::class.java) {
                HeartbeatHttp().get("http://127.0.0.1:1", path, signer)
            }
        }
    }

    @Test
    fun signedEnrollRequiresHttpsAndRejectsLegacySecretField() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val signer = DeviceRequestSigner(pair.private, pair.public)
        val client = HeartbeatHttp()
        assertThrows(IllegalArgumentException::class.java) {
            client.postSignedEnroll("http://127.0.0.1:1", JSONObject().put("device_identifier", "dev-1"), signer)
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.postSignedEnroll("https://127.0.0.1:1", JSONObject().put("secret", "leaked"), signer)
        }
    }

    @Test
    fun structured401CodesProduceActionableMessages() {
        withServer(401, """{"error":"Unauthorized","code":"clock_skew"}""") { url, _ ->
            val err = assertThrows(HttpError::class.java) {
                HeartbeatHttp().post(url, "/api/v1/fleet/android_dpc/heartbeat", JSONObject())
            }
            assertEquals(401, err.code)
            assertEquals("clock_skew", err.errorCode)
            assertTrue(err.message.orEmpty().contains("clock", ignoreCase = true))
        }
        withServer(401, """{"error":"Unauthorized","code":"host_revoked"}""") { url, _ ->
            val err = assertThrows(HttpError::class.java) {
                HeartbeatHttp().post(url, "/api/v1/fleet/android_dpc/heartbeat", JSONObject())
            }
            assertEquals(401, err.code)
            assertEquals("host_revoked", err.errorCode)
            assertTrue(err.message.orEmpty().contains("removed", ignoreCase = true))
        }
    }

    @Test
    fun autoUnenrollTriggersOnlyOnSignedHostRevokedOutsideRecovery() {
        val revoked = HttpError(401, "Device was removed from Fleet (HTTP 401)", "host_revoked")
        val clockSkew = HttpError(401, "Device clock out of sync", "clock_skew")
        val bare401 = HttpError(401, "Fleet replied HTTP 401", "")
        val badSig = HttpError(401, "Invalid signature", "invalid_signature")

        assertTrue(com.fleet.dpc.feature.heartbeat.Heartbeat.shouldAutoUnenroll(revoked, signed = true, recoveryInProgress = false))
        assertFalse(com.fleet.dpc.feature.heartbeat.Heartbeat.shouldAutoUnenroll(revoked, signed = false, recoveryInProgress = false))
        assertFalse(com.fleet.dpc.feature.heartbeat.Heartbeat.shouldAutoUnenroll(revoked, signed = true, recoveryInProgress = true))
        assertFalse(com.fleet.dpc.feature.heartbeat.Heartbeat.shouldAutoUnenroll(clockSkew, signed = true, recoveryInProgress = false))
        assertFalse(com.fleet.dpc.feature.heartbeat.Heartbeat.shouldAutoUnenroll(bare401, signed = true, recoveryInProgress = false))
        assertFalse(com.fleet.dpc.feature.heartbeat.Heartbeat.shouldAutoUnenroll(badSig, signed = true, recoveryInProgress = false))
    }
}
