@file:JvmName("DpcEndpointInterop")

package com.fleet.dpc

import com.fleet.dpc.core.network.DeviceRequestSigner
import com.fleet.dpc.core.network.HeartbeatHttp
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.core.persistence.TrustedEnrollmentState
import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.configuration.ConfigApplier
import com.fleet.dpc.feature.configuration.ConfigUpdate
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.json.JSONObject
import org.json.JSONArray

/** Runs the Android application path with disposable TLS trust and a software reporting key. */
fun main(args: Array<String>) {
    val (old, candidate, pem, device) = args
    require(listOf(old, candidate).all { it.startsWith("https://localhost:") })
    val certificates = CertificateFactory.getInstance("X.509")
    val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("fixture", File(pem).inputStream().use(certificates::generateCertificate))
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(anchors)
    }.trustManagers.single() as X509TrustManager
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val http = HeartbeatHttp(HeartbeatHttp().client.newBuilder().sslSocketFactory(tls.socketFactory, trust).build())
    val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
    val deviceKey = keys.generateKeyPair()
    val signer = DeviceRequestSigner(deviceKey.private, deviceKey.public)
    val configKey = keys.generateKeyPair()
    val online = args.getOrNull(4) == "online"
    val configAnchor = ConfigUpdate.b64urlEncode(configKey.public.encoded)
    println(if (online) JSONObject().put("device_key", signer.publicKeySpki).put("config_key", configAnchor) else signer.publicKeySpki)
    System.out.flush()
    val host = readln()
    fun enroll(identifier: String): EnrollmentClearTest.FakePrefs {
        val saved = EnrollmentClearTest.FakePrefs()
        saved.edit().putString(DpcConfig.KEY_SERVER_URL, old).putString(DpcConfig.KEY_DEVICE_ID, identifier)
            .putString(DpcConfig.KEY_MANAGEMENT_MODE, "device_owner").putBoolean(DpcConfig.KEY_ENROLLED, true)
            .putString(DpcConfig.KEY_GATEWAY_URL, "wss://retained.invalid").putString("fixture_policy", "retained").commit()
        val state = TrustedEnrollmentState(old, "device_owner", "fleet_dpc_request_fixture", signer.keyId,
            hostUuid = host, recoveryDeviceId = identifier)
        val recovery = DpcConfig.keyRecoveryStore(saved)
        recovery.save(null, state)
        recovery.confirm(state)
        return saved
    }
    val saved = enroll(device)
    val before = saved.all.toMap()
    val now = System.currentTimeMillis() / 1000L
    fun signedUpdate(target: String, identifier: String, time: Long, nonce: String, expiry: Long = now + 240): JSONObject {
        val body = JSONObject().put("v", 1).put("server_url", target).put("device_identifier", identifier)
            .put("iat", time).put("exp", expiry).put("nonce", nonce).toString().toByteArray(Charsets.UTF_8)
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(configKey.private)
            update(body)
            sign()
        }
        return JSONObject().put("payload", ConfigUpdate.b64urlEncode(body)).put("sig", ConfigUpdate.b64urlEncode(signature))
    }
    fun link(target: String, identifier: String, time: Long, nonce: String): ConfigUpdate.Validated {
        val wire = signedUpdate(target, identifier, time, nonce)
        return ConfigUpdate.parseAndValidate(wire.getString("payload"), wire.getString("sig"),
            configAnchor, now, currentDeviceIdentifier = identifier)
    }
    fun confirm(server: String) = http.post(server, HeartbeatHttp.VERIFY_BINDING,
        JSONObject().put("enrollment_id", device), signer)
    check(confirm(old).getString("host_uuid") == host)
    if (online) {
        println(JSONObject().put("good", signedUpdate(candidate, device, now, "online-update"))
            .put("wrong_device", signedUpdate(candidate, "another-device", now, "wrong-scope"))
            .put("expired", signedUpdate(candidate, device, now - 60, "expired", now - 20))
            .put("conflict", signedUpdate(candidate, device, now, "different-command")))
        System.out.flush()
        val uuid = readln()
        val heartbeat = "/api/v1/fleet/android_dpc/heartbeat"
        val results = "/api/v1/fleet/android_dpc/results"
        fun fetch(server: String) = http.post(server, heartbeat, JSONObject(), signer)
        var probes = 0
        val dispatcher = CommandDispatcher { type, payload, id ->
            check(type == "config_update" && id == uuid)
            val outcome = ConfigApplier.applyCommand(saved, id, payload, configAnchor, http) {
                probes++
                signer
            }
            if (outcome is ConfigApplier.Outcome.Refused) error(outcome.reason)
        }
        fun dispatch(commands: JSONArray): JSONObject {
            check(commands.length() == 1 && commands.getJSONObject(0).getString("command_uuid") == uuid)
            val result = dispatcher.execute(commands)
            check(result.getJSONArray("results").getJSONObject(0).getString("status") == "acknowledged")
            return result
        }
        val commands = fetch(old).getJSONArray("commands")
        val firstResult = dispatch(commands)
        check(probes == 1 && saved.getString(DpcConfig.KEY_SERVER_URL, null) == candidate)
        check(confirm(old).getString("host_uuid") == host)
        val committed = saved.all.toMap()
        // Simulate interruption before the result reached the old listener.
        // The new listener returns the same still-pending command.
        val retry = dispatch(fetch(candidate).getJSONArray("commands"))
        check(probes == 1 && saved.all == committed && firstResult.similar(retry))
        val altered = JSONObject(commands.getJSONObject(0).toString())
        altered.getJSONObject("payload").put("sig", "tampered")
        val denied = dispatcher.execute(JSONArray().put(altered)).getJSONArray("results").getJSONObject(0)
        check(denied.getString("status") == "error" && probes == 1 && saved.all == committed)
        http.post(candidate, results, retry, signer)
        http.post(old, results, firstResult, signer)
        check((fetch(candidate).optJSONArray("commands")?.length() ?: 0) == 0)
        check(confirm(candidate).getString("host_uuid") == host && confirm(old).getString("host_uuid") == host)
        println("Online command migrated through signed HTTPS; redelivery after a lost result acknowledged without another probe; both TLS listeners remained reachable")
        return
    }
    println("Existing binding confirmed on the former Fleet TLS endpoint")
    System.out.flush()
    check(readln() == "old-down")
    try {
        confirm(old)
        error("Former endpoint is still reachable")
    } catch (_: IOException) {
        // Independent, signed config must work with no access to the former address.
    }
    val refused = enroll("different-enrollment")
    val refusedBefore = refused.all.toMap()
    check(ConfigApplier.apply(refused, link(candidate, "different-enrollment", now, "wrong-scope"), http) { signer }
        is ConfigApplier.Outcome.Refused)
    check(refused.all == refusedBefore)
    val update = link(candidate, device, now, "move")
    check(ConfigApplier.apply(saved, update, HeartbeatHttp()) { signer } is ConfigApplier.Outcome.Refused)
    check(saved.all == before)
    saved.failNextCommit = true
    check(ConfigApplier.apply(saved, update, http) { signer } is ConfigApplier.Outcome.Refused)
    check(saved.all == before)
    println("Wrong enrollment, untrusted TLS and failed commit preserved endpoint, binding and replay state")
    check(ConfigApplier.apply(saved, update, http) { signer } == ConfigApplier.Outcome.Applied(candidate, null))
    val after = before + mapOf(DpcConfig.KEY_SERVER_URL to candidate,
        DpcConfig.KEY_LAST_CONFIG_IAT to now, DpcConfig.KEY_CONFIG_NONCE_PREFIX + "move" to true)
    check(saved.all == after && confirm(candidate).getString("host_uuid") == host)
    var contacted = false
    val load = { _: String -> contacted = true; signer }
    check(ConfigApplier.apply(saved, update, http, load) is ConfigApplier.Outcome.Refused)
    check(ConfigApplier.apply(saved, link(old, device, now - 1, "rollback"), http, load) is ConfigApplier.Outcome.Refused)
    check(saved.all == after && !contacted)
    println("Offline signed migration retained host, reporting key and policy; replay and rollback denied before networking")
}
