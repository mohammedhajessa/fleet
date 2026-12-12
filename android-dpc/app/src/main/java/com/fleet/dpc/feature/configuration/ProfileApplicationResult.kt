package com.fleet.dpc.feature.configuration

import org.json.JSONArray
import org.json.JSONObject

/** Results for the existing apply_profile setter/read-back path; never an alternative policy engine. */
internal class ProfileApplicationResult(val checksum: String) {
    private val settings = JSONArray()
    val verified: Boolean get() = (0 until settings.length()).all {
        settings.getJSONObject(it).getString("status") == "verified"
    }
    val awaitingVerification: Boolean get() = !verified && (0 until settings.length()).all {
        val setting = settings.getJSONObject(it)
        // Fleet's pending protocol requires Android configuration read-back,
        // which is not available for the status bar on older Android versions.
        setting.getString("status") == "verified" ||
            (setting.getString("status") == "unverified" && setting.getString("setting") == "fleetDpcBrowserPolicy")
    }

    fun setting(name: String, operation: String, expected: Any, apply: () -> Unit, readBack: () -> Any?) {
        val result = JSONObject().put("setting", name).put("operation", operation).put("expected", expected)
        try {
            apply()
            // The supplied read-back throws on mismatch. observed is available for scalar policies.
            val observed = readBack()
            if (name == "statusBarDisabled" && observed == null) {
                result.put("status", "unverified")
                result.put("detail", "Android accepted the status bar setting; independent verification is unavailable below API 34")
            } else {
                if (name in setOf("statusBarDisabled", "cameraDisabled", "bluetoothDisabled", "setWallpaperDisabled", "funDisabled", "fleetDpcDebuggingDisabled", "factoryResetDisabled", "networkResetDisabled", "fleetDpcAppsControlDisabled", "usbFileTransferDisabled", "usbDataSignalingDisabled")) {
                    check(observed == expected) { "$name read-back did not match requested $expected (observed $observed)" }
                }
                if (observed != null) result.put("observed", observed)
                if (name == "fleetDpcBrowserPolicy" && observed is JSONObject && observed.optJSONObject("browser")?.optString("enforcement") == "unverified") {
                    result.put("status","unverified")
                    result.put("detail","Delivery completed; Android configuration read-back succeeded; browser enforcement not independently verified")
                } else result.put("status", "verified")
            }
        } catch (e: Exception) {
            result.put("status", if (e is UnsupportedOperationException) "unsupported" else "failed")
            result.put("detail", "$name: " + (if (e is UnsupportedOperationException) "Unsupported capability: " else "Application/read-back failed: ") + e.message.orEmpty())
        }
        settings.put(result)
    }

    fun json(): JSONObject = JSONObject().put("version", 1).put("checksum", checksum).put("settings", settings)

    fun requireVerified(): JSONObject {
        if (awaitingVerification) throw ProfileVerificationPendingException(this)
        if (!verified) throw ProfileApplicationException(this)
        return json()
    }

    fun failureReason(): String = (0 until settings.length()).map { settings.getJSONObject(it) }
        .filter { it.getString("status") != "verified" }
        .joinToString("; ") { it.optString("detail") }.take(1000)
}

internal class ProfileApplicationException(val result: ProfileApplicationResult) :
    IllegalStateException(result.failureReason())

/** Delivery/read-back completed, but there is no reliable browser enforcement attestation. */
internal class ProfileVerificationPendingException(val result: ProfileApplicationResult) :
    IllegalStateException(result.failureReason())
