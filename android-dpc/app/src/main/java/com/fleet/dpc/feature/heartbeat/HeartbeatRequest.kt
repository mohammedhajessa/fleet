package com.fleet.dpc.feature.heartbeat

import org.json.JSONArray
import org.json.JSONObject

/** Assemble the existing heartbeat payload; the coordinator owns when and where it is sent. */
internal object HeartbeatRequest {
    fun build(
        deviceId: String?,
        secret: String?,
        version: String,
        osInfo: () -> JSONObject,
        hardwareInfo: () -> JSONObject,
        appInventory: () -> JSONObject,
        capabilities: () -> JSONObject,
        notifications: () -> JSONArray,
        appliedProfileChecksum: String? = null,
        readBackProfileChecksum: String? = null,
    ): JSONObject = JSONObject().apply {
        put("device_identifier", deviceId)
        put("secret", secret)
        put("dpc_version", version)
        put("os_info", osInfo())
        put("hardware_info", hardwareInfo())
        put("app_inventory", appInventory())
        put("capabilities", capabilities())
        put("notifications", notifications())
        if (appliedProfileChecksum != null) put("applied_profile_checksum", appliedProfileChecksum)
        if (readBackProfileChecksum != null) put("read_back_profile_checksum",readBackProfileChecksum)
    }
}
