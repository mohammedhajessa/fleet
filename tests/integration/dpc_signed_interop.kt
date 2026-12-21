@file:JvmName("DpcSignedInterop")

package com.fleet.dpc

import com.fleet.dpc.core.network.DeviceRequestSigner
import com.fleet.dpc.core.network.HeartbeatHttp
import com.fleet.dpc.core.persistence.TrustedEnrollmentState
import com.fleet.dpc.core.persistence.TrustedEnrollmentStore
import com.fleet.dpc.feature.enrollment.TrustedEnrollment
import com.fleet.dpc.feature.heartbeat.HeartbeatRequest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.json.JSONArray
import org.json.JSONObject

/** Uses the DPC's wire signer with an ephemeral software key for the loopback fixture. */
fun main(args: Array<String>) {
    val (server, pem) = args
    require(server.startsWith("https://127.0.0.1:"))
    val certificate = File(pem).inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
    val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("fixture", certificate)
    }
    val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(anchors)
    }.trustManagers.single() as X509TrustManager
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
    val http = HeartbeatHttp(HeartbeatHttp().client.newBuilder().sslSocketFactory(tls.socketFactory, manager).build())
    val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val signer = DeviceRequestSigner(pair.private, pair.public)
    if (args.getOrNull(2) == "trusted") {
        testTrustedEnrollment(server, http, signer, File(args[3]))
        return
    }
    if (args.getOrNull(2) == "recovery") {
        testTrustedEnrollment(server, http, signer, File(args[3]), recoveryDeviceId = args[4], expectedCommand = args[5])
        return
    }
    // Export only the ephemeral public key, then wait for the fixture to bind it.
    println(Base64.getEncoder().encodeToString(pair.public.encoded))
    System.out.flush()
    check(readln() == "ready")

    val heartbeat = HeartbeatRequest.build(
        null, null, "signed-fixture",
        osInfo = { JSONObject().put("label", "اختبار") },
        hardwareInfo = { JSONObject().put("model", "synthetic") },
        appInventory = { JSONObject().put("apps", JSONArray()) },
        capabilities = { JSONObject().put("device_owner", true) },
        notifications = { JSONArray() },
    ).put("inventory_reporting_version", 1)
    val reply = http.post(server, "/api/v1/fleet/android_dpc/heartbeat", heartbeat, signer)
    check(reply.getJSONObject("inventory_reporting").getJSONObject("baselines").length() == 3)
    val command = reply.getJSONArray("commands").getJSONObject(0)
    check(command.getString("command_type") == "inventory")
    val result = JSONObject().put("results", JSONArray().put(JSONObject()
        .put("command_uuid", command.getString("command_uuid")).put("status", "acknowledged")))
    http.post(server, "/api/v1/fleet/android_dpc/results", result, signer)
    http.post(server, "/api/v1/fleet/android_dpc/results", result, signer)
    println("Signed heartbeat accepted; three inventory baselines; signed result retried")
}

private fun testTrustedEnrollment(
    server: String,
    http: HeartbeatHttp,
    signer: DeviceRequestSigner,
    journal: File,
    recoveryDeviceId: String? = null,
    expectedCommand: String? = null,
) {
    val mode = "device_owner"
    var provisionedAlias: String? = null
    var keyCreations = 0
    val accessKey = { alias: String, expectedKeyId: String? ->
        if (provisionedAlias == null) {
            check(expectedKeyId == null)
            provisionedAlias = alias
            keyCreations++
        }
        check(provisionedAlias == alias && (expectedKeyId == null || signer.keyId == expectedKeyId))
        signer
    }
    if (recoveryDeviceId != null) FileEnrollmentStore(journal).seedEnrollment(server, mode, recoveryDeviceId)
    val prepared = TrustedEnrollment(FileEnrollmentStore(journal), accessKey, http).prepare(server, mode, recoveryDeviceId)
    check(prepared.keyId == signer.keyId)
    println(signer.publicKeySpki)
    System.out.flush()
    val approval = readln()
    val host = JSONObject(approval).getString("host_uuid")
    try {
        TrustedEnrollment(FileEnrollmentStore(journal), accessKey, http).complete(approval, mode)
        error("The fixture should drop the committed reply")
    } catch (_: IOException) {
        val saved = journal.readText()
        val pending = checkNotNull(FileEnrollmentStore(journal).read())
        check(pending.hostUuid == host && pending.keyId == signer.keyId && pending.alias == prepared.alias)
        check(!saved.contains(JSONObject(approval).getString("authorization")) &&
            !saved.contains(JSONObject(approval).getString("challenge")))
        if (recoveryDeviceId != null) {
            FileEnrollmentStore(journal).assertEnrollment(server, mode, recoveryDeviceId, pending = true)
        }
    }
    println("Pending binding recovered from disk; grant and challenge were not persisted")
    System.out.flush()
    check(readln() == "resume")
    val reloaded = FileEnrollmentStore(journal)
    val recovered = checkNotNull(TrustedEnrollment(reloaded, accessKey, http).resume(mode))
    check(recovered.hostUuid == host && recovered.keyId == signer.keyId && recovered.alias == prepared.alias)
    check(reloaded.read() == null && keyCreations == 1)
    println("Signed confirmation promoted the original binding without another activation or key generation")
    if (recoveryDeviceId != null) {
        reloaded.assertEnrollment(server, mode, recoveryDeviceId, pending = false)
        check(readln() == "report")
        val commands = http.post(server, "/api/v1/fleet/android_dpc/heartbeat", JSONObject(), signer).getJSONArray("commands")
        check(commands.length() == 1 && commands.getJSONObject(0).getString("command_uuid") == expectedCommand)
        println("Replacement key reported and received work queued before recovery")
    }
}

private class FileEnrollmentStore(private val journal: File) : TrustedEnrollmentStore {
    private fun snapshot() = if (journal.exists()) JSONObject(journal.readText()) else JSONObject()

    override fun read(): TrustedEnrollmentState? =
        snapshot().optString("pending").takeIf(String::isNotEmpty)?.let(TrustedEnrollmentState::decode)

    override fun save(expected: TrustedEnrollmentState?, state: TrustedEnrollmentState) {
        check(!snapshot().has("binding") && read() == expected)
        write(snapshot().put("pending", state.encode()))
    }

    override fun confirm(state: TrustedEnrollmentState) {
        check(read() == state)
        val saved = snapshot().put("binding", state.binding).put("host_uuid", state.hostUuid)
        saved.remove("pending")
        write(saved)
    }

    fun seedEnrollment(server: String, mode: String, device: String) {
        check(!journal.exists())
        write(JSONObject().put("enrolled", true).put("server", server).put("mode", mode)
            .put("device", device).put("policy", "retained"))
    }

    fun assertEnrollment(server: String, mode: String, device: String, pending: Boolean) {
        val stored = snapshot()
        check(stored.getBoolean("enrolled") && stored.getString("server") == server &&
            stored.getString("mode") == mode && stored.getString("device") == device && stored.getString("policy") == "retained")
        check(stored.has("pending") == pending && stored.has("binding") != pending)
    }

    private fun write(value: JSONObject) {
        val temporary = File(journal.parentFile, journal.name + ".tmp")
        temporary.writeText(value.toString())
        Files.move(temporary.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
