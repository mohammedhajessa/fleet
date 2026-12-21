package com.fleet.dpc.core.persistence

import org.json.JSONObject

/** Only public recovery metadata survives process death; the grant stays in memory. */
internal data class TrustedEnrollmentState(
    val serverUrl: String,
    val mode: String,
    val alias: String,
    val keyId: String? = null,
    val hostUuid: String? = null,
    val recoveryDeviceId: String? = null,
) {
    val binding: String get() = "$alias:${checkNotNull(keyId)}"

    fun encode(): String = JSONObject()
        .put("server_url", serverUrl)
        .put("mode", mode)
        .put("alias", alias)
        .put("key_id", keyId)
        .put("host_uuid", hostUuid)
        .put("recovery_device_id", recoveryDeviceId)
        .toString()

    companion object {
        fun decode(encoded: String): TrustedEnrollmentState = JSONObject(encoded).let {
            TrustedEnrollmentState(
                it.getString("server_url"), it.getString("mode"), it.getString("alias"),
                it.optString("key_id").takeIf(String::isNotEmpty),
                it.optString("host_uuid").takeIf(String::isNotEmpty),
                it.optString("recovery_device_id").takeIf(String::isNotEmpty),
            )
        }
    }
}

internal interface TrustedEnrollmentStore {
    fun read(): TrustedEnrollmentState?
    fun save(expected: TrustedEnrollmentState?, state: TrustedEnrollmentState)
    fun confirm(state: TrustedEnrollmentState)
}
