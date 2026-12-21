@file:JvmName("DpcKeyRotationInterop")

package com.fleet.dpc

import com.fleet.dpc.core.network.DeviceRequestSigner
import com.fleet.dpc.core.network.HeartbeatHttp
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.core.persistence.TrustedEnrollmentState
import com.fleet.dpc.feature.enrollment.RoutineKeyRotation
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.json.JSONObject

/** Actual Kotlin rotation coordinator with fixture P-256 software keys and normal TLS verification. */
fun main(args: Array<String>) {
    val (server, pem, device) = args
    require(server.startsWith("https://localhost:"))
    val certificates = CertificateFactory.getInstance("X.509")
    val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("fixture", File(pem).inputStream().use(certificates::generateCertificate))
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(anchors)
    }.trustManagers.single() as X509TrustManager
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val keygen = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
    fun signer() = keygen.generateKeyPair().let { DeviceRequestSigner(it.private, it.public) }
    val current = signer()
    val replacement = signer()
    println(JSONObject().put("current", current.publicKeySpki).put("replacement", replacement.publicKeySpki))
    System.out.flush()
    val fixture = JSONObject(readln())
    val host = fixture.getString("host_uuid")
    val command = fixture.getString("command_uuid")

    val client = HeartbeatHttp().client.newBuilder().sslSocketFactory(tls.socketFactory, trust).build()
    val http = HeartbeatHttp(client)
    val heartbeat = "/api/v1/fleet/android_dpc/heartbeat"
    fun commands(key: DeviceRequestSigner) = http.post(server, heartbeat, JSONObject(), key)
        .getJSONArray("commands").getJSONObject(0)
    fun expectDenied(call: () -> Unit) {
        try {
            call()
            error("Unauthorized rotation request succeeded")
        } catch (e: HttpError) {
            check(e.code == 401) { "Expected HTTP 401, got ${e.code}" }
        }
    }
    check(commands(current).getString("command_uuid") == command)
    expectDenied { commands(replacement) }
    expectDenied {
        http.post(server, HeartbeatHttp.ROTATION_PREPARE, JSONObject().put("replacement_key_id", replacement.keyId), signer())
    }

    val prefs = EnrollmentClearTest.FakePrefs()
    prefs.edit().putString(DpcConfig.KEY_SERVER_URL, server).putString(DpcConfig.KEY_DEVICE_ID, device)
        .putString(DpcConfig.KEY_MANAGEMENT_MODE, "device_owner").putBoolean(DpcConfig.KEY_ENROLLED, true)
        .putString(DpcConfig.KEY_GATEWAY_URL, "wss://retained.invalid").putString("fixture_policy", "retained").commit()
    val confirmed = TrustedEnrollmentState(server, "device_owner", "fleet_dpc_request_fixture_current",
        current.keyId, host, device)
    val seed = DpcConfig.keyRecoveryStore(prefs)
    seed.save(null, confirmed)
    seed.confirm(confirmed)
    val binding = checkNotNull(DpcConfig.endpointBinding(prefs))
    val initialized = prefs.all.toMap()
    var alias: String? = null
    val open = { candidate: String, expected: String? ->
        check((alias == null || alias == candidate) && (expected == null || expected == replacement.keyId))
        alias = candidate
        replacement
    }
    val store = DpcConfig.keyRotationStore(prefs, binding)
    var lostGrant: JSONObject? = null
    var lostCommit = false
    val lossy = HeartbeatHttp(client.newBuilder().addInterceptor { chain ->
        val response = chain.proceed(chain.request())
        val path = response.request.url.encodedPath
        if (response.isSuccessful && path == HeartbeatHttp.ROTATION_PREPARE && lostGrant == null) {
            response.use { lostGrant = JSONObject(it.body!!.string()) }
            throw IOException("Fixture dropped the prepared grant")
        }
        if (response.isSuccessful && path == HeartbeatHttp.ROTATION_COMPLETE && !lostCommit) {
            response.close()
            lostCommit = true
            throw IOException("Fixture dropped the committed reply")
        }
        response
    }.build())
    fun attempt() {
        try {
            RoutineKeyRotation(store, open, { saved ->
                check(saved == binding.signingBinding)
                current
            }, lossy).rotate(binding)
            error("Expected an interrupted rotation")
        } catch (_: IOException) {
            check(DpcConfig.endpointBinding(prefs) == binding)
        }
    }
    attempt()
    val draft = checkNotNull(store.read())
    check(draft.hostUuid == null && draft.keyId == replacement.keyId)
    val grant = checkNotNull(lostGrant)
    val proof = JSONObject().put("authorization", grant.getString("authorization"))
        .put("challenge", grant.getString("challenge")).put("public_key", replacement.publicKeySpki)
        .put("host_uuid", host).put("management_mode", "device_owner")
    expectDenied { http.post(server, HeartbeatHttp.ROTATION_COMPLETE, proof, signer()) }
    expectDenied {
        val wrongChallenge = JSONObject(proof.toString()).put("challenge", "a".repeat(42) + "A")
        http.post(server, HeartbeatHttp.ROTATION_COMPLETE, wrongChallenge, replacement)
    }
    check(commands(current).getString("command_uuid") == command)
    attempt()
    check(lostCommit)
    val pending = checkNotNull(store.read())
    check(pending.alias == draft.alias && pending.hostUuid == host && pending.keyId == replacement.keyId)
    check(!pending.encode().contains(grant.getString("authorization")) && !pending.encode().contains(grant.getString("challenge")))
    expectDenied { commands(current) }
    expectDenied { http.post(server, HeartbeatHttp.ROTATION_COMPLETE, proof, replacement) }
    val reopened = DpcConfig.keyRotationStore(prefs, binding)
    RoutineKeyRotation(reopened, open, { error("Lost reply must be confirmed without using the retired key") }, http)
        .rotate(binding)
    val rotated = checkNotNull(DpcConfig.endpointBinding(prefs))
    check(rotated == binding.copy(signingBinding = pending.binding))
    check(prefs.all.filterKeys { it != "request_signing_binding" } ==
        initialized.filterKeys { it != "request_signing_binding" })
    val delivered = commands(replacement)
    check(delivered.getString("command_uuid") == command && delivered.getString("host_uuid") == host)
    println("Current key authorized rotation; wrong proof and the retired key returned 401; dropped prepare and commit replies recovered on the same host and command")
    System.out.flush()
    check(readln() == "older-key-rows")
    expectDenied { commands(current) }
    println("Retired key denied when only credential rows were rolled back; committed rotation fence remained authoritative")
}
