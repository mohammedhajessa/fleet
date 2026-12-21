package com.fleet.dpc.feature.enrollment

import com.fleet.dpc.core.network.DeviceRequestSigner
import com.fleet.dpc.core.network.HeartbeatHttp
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.core.persistence.TrustedEnrollmentState
import com.fleet.dpc.core.persistence.TrustedEnrollmentStore
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/** Coordinates independently approved key enrollment or in-place key recovery. */
internal class TrustedEnrollment(
    private val store: TrustedEnrollmentStore,
    private val openKey: (alias: String, expectedKeyId: String?) -> DeviceRequestSigner,
    private val http: HeartbeatHttp,
) {
    fun prepare(server: String, mode: String, recoveryDeviceId: String? = null): TrustedEnrollmentState {
        require(mode == "device_owner" || mode == "profile_owner") { "Unsupported management mode" }
        val url = server.trim().toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
            "Trusted enrollment requires a Fleet HTTPS address"
        }
        val endpoint = if (recoveryDeviceId == null) url.toString().trimEnd('/') else server.trimEnd('/')
        val draft = store.read() ?: TrustedEnrollmentState(
            endpoint, mode, "fleet_dpc_request_${UUID.randomUUID()}", recoveryDeviceId = recoveryDeviceId,
        ).also {
            // Persist the alias before key generation. If interrupted after
            // generation, the next attempt reopens the same Keystore entry.
            store.save(null, it)
        }
        require(draft.serverUrl == endpoint && draft.mode == mode && draft.recoveryDeviceId == recoveryDeviceId) {
            "The pending approval belongs to a different enrollment"
        }
        val signer = openKey(draft.alias, draft.keyId)
        if (draft.keyId != null) {
            check(draft.keyId == signer.keyId) { "Reporting key does not match pending enrollment" }
            return draft
        }
        return draft.copy(keyId = signer.keyId).also { store.save(draft, it) }
    }

    fun complete(approvalJson: String, mode: String): TrustedEnrollmentState {
        val draft = checkNotNull(store.read()) { "Prepare the reporting key first" }
        require(draft.mode == mode && draft.keyId != null) { "The prepared key does not match this profile" }
        require(approvalJson.length <= 2048) { "Invalid approval" }
        val approval = JSONObject(approvalJson)
        val authorization = approval.getString("authorization")
        val challenge = approval.getString("challenge")
        val uuid = approval.getString("host_uuid")
        require(token.matches(authorization) && token.matches(challenge) && UUID.fromString(uuid).toString() == uuid) {
            "Invalid approval"
        }
        require(draft.hostUuid == null || draft.hostUuid == uuid) { "A different host is already pending" }
        val signer = openKey(draft.alias, draft.keyId)
        check(signer.keyId == draft.keyId) { "Reporting key does not match pending enrollment" }
        val pending = draft.copy(hostUuid = uuid)
        // Write the recovery tuple before sending proof. The one-time grant is
        // never persisted or put into a URL, even if the request times out.
        store.save(draft, pending)
        val body = JSONObject()
            .put("authorization", authorization)
            .put("challenge", challenge)
            .put("public_key", signer.publicKeySpki)
        val path = if (pending.recoveryDeviceId == null) HeartbeatHttp.TRUSTED_COMPLETE else {
            body.put("host_uuid", uuid).put("enrolled_device_id", pending.recoveryDeviceId)
                .put("management_mode", pending.mode)
            HeartbeatHttp.RECOVERY_COMPLETE
        }
        val receipt = http.post(pending.serverUrl, path, body, signer)
        return confirm(pending, receipt)
    }

    fun resume(mode: String): TrustedEnrollmentState? {
        val pending = store.read() ?: return null
        val uuid = pending.hostUuid ?: return null
        require(pending.mode == mode && pending.keyId != null) { "The pending approval does not match this profile" }
        val signer = openKey(pending.alias, pending.keyId)
        check(signer.keyId == pending.keyId) { "Reporting key does not match pending enrollment" }
        return try {
            val path = if (pending.recoveryDeviceId == null) HeartbeatHttp.TRUSTED_CONFIRM else HeartbeatHttp.RECOVERY_CONFIRM
            val receipt = http.post(pending.serverUrl, path, JSONObject().put("host_uuid", uuid), signer)
            confirm(pending, receipt)
        } catch (error: HttpError) {
            if (error.code == 401) null else throw error
        }
    }

    private fun confirm(pending: TrustedEnrollmentState, receipt: JSONObject): TrustedEnrollmentState {
        check(receipt.optString("host_uuid") == pending.hostUuid &&
            receipt.optString("key_id") == pending.keyId && receipt.optString("management_mode") == pending.mode) {
            "Fleet did not confirm the expected host and reporting key"
        }
        store.confirm(pending)
        return pending
    }

    private companion object {
        val token = Regex("[A-Za-z0-9_-]{43}")
    }
}
