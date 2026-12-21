package com.fleet.dpc.feature.enrollment

import com.fleet.dpc.core.network.DeviceRequestSigner
import com.fleet.dpc.core.network.HeartbeatHttp
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.core.persistence.TrustedEnrollmentState
import com.fleet.dpc.core.persistence.TrustedEnrollmentStore
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/** Reopens the same proposed key after interruption and never stores a grant. */
internal class RoutineKeyRotation(
    private val store: TrustedEnrollmentStore,
    private val openKey: (alias: String, expectedKeyId: String?) -> DeviceRequestSigner,
    private val loadKey: (String) -> DeviceRequestSigner,
    private val http: HeartbeatHttp,
) {
    fun rotate(binding: DpcConfig.EndpointBinding) {
        val url = binding.server.toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        val server = binding.server.trimEnd('/')
        var state = store.read() ?: TrustedEnrollmentState(
            server, binding.mode, "fleet_dpc_request_${UUID.randomUUID()}", recoveryDeviceId = binding.device,
        ).also { store.save(null, it) }
        require(state.recoveryDeviceId == binding.device && state.mode == binding.mode)
        if (state.serverUrl != server) {
            check(state.hostUuid == null) { "A submitted rotation belongs to another endpoint" }
            val relocated = state.copy(serverUrl = server)
            store.save(state, relocated)
            state = relocated
        }
        val replacement = openKey(state.alias, state.keyId)
        if (state.keyId == null) {
            val ready = state.copy(keyId = replacement.keyId)
            store.save(state, ready)
            state = ready
        }
        check(state.keyId == replacement.keyId)

        if (state.hostUuid != null) {
            val confirmed = try {
                http.post(server, HeartbeatHttp.VERIFY_BINDING,
                    JSONObject().put("enrollment_id", binding.device), replacement)
            } catch (e: HttpError) {
                if (e.code == 401) null else throw e
            }
            if (confirmed != null) {
                confirm(state, confirmed)
                return
            }
        }
        val grant = http.post(server, HeartbeatHttp.ROTATION_PREPARE,
            JSONObject().put("replacement_key_id", replacement.keyId), loadKey(binding.signingBinding))
        val host = grant.getString("host_uuid")
        val authorization = grant.getString("authorization")
        val challenge = grant.getString("challenge")
        require(UUID.fromString(host).toString() == host && token.matches(authorization) && token.matches(challenge) &&
            grant.getString("management_mode") == state.mode && (state.hostUuid == null || state.hostUuid == host) &&
            (binding.hostUuid == null || binding.hostUuid == host)) { "Rotation approval does not match the existing host" }
        val submitted = state.copy(hostUuid = host)
        store.save(state, submitted)
        val receipt = http.post(server, HeartbeatHttp.ROTATION_COMPLETE, JSONObject()
            .put("authorization", authorization).put("challenge", challenge)
            .put("public_key", replacement.publicKeySpki).put("host_uuid", host)
            .put("management_mode", state.mode), replacement)
        confirm(submitted, receipt)
    }

    private fun confirm(state: TrustedEnrollmentState, receipt: JSONObject) {
        check(receipt.optString("host_uuid") == state.hostUuid && receipt.optString("key_id") == state.keyId &&
            receipt.optString("management_mode") == state.mode) { "Fleet did not confirm the expected replacement" }
        store.confirm(state)
    }

    private companion object {
        val token = Regex("[A-Za-z0-9_-]{43}")
    }
}
