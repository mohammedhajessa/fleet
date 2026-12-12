package com.fleet.dpc.runtime

import android.app.Activity
import android.app.Instrumentation
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Works against v99 as well as current APK: deliberately links to NO production classes. */
class ReadOnlySnapshotInstrumentation : Instrumentation() {
    private lateinit var options: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        options = arguments
        start()
    }

    override fun onStart() {
        try {
            val keyHex = options.getString("audit_key") ?: error("missing ephemeral audit key")
            check(keyHex.length == 64 && keyHex.all { it in "0123456789abcdefABCDEF" })
            val key = ByteArray(32) { keyHex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            val ctx = targetContext
            val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val prefs = ctx.getSharedPreferences("fleet_dpc", Context.MODE_PRIVATE)
            val secure = ctx.getSharedPreferences("fleet_dpc_secure", Context.MODE_PRIVATE)
            fun tag(label: String, value: String?): String {
                if (value == null) return "absent"
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(key, "HmacSHA256"))
                return mac.doFinal("$label\u0000$value".toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            }
            val summary = listOf(
                "owner=${dpm.isDeviceOwnerApp(ctx.packageName)}",
                "admin=${dpm.isAdminActive(ComponentName(ctx.packageName, "com.fleet.dpc.feature.devicepolicy.FleetDeviceAdminReceiver"))}",
                "enrolled=${prefs.getBoolean("enrolled", false)}",
                "server=${tag("server", prefs.getString("server_url", null))}",
                "device=${tag("device", prefs.getString("device_identifier", null))}",
                "credential=${tag("secret", prefs.getString("secret", null))}",
                "mode=${tag("mode", prefs.getString("management_mode", null))}",
                "gateway=${tag("gateway", prefs.getString("gateway_url", null))}",
                "secure_keys=${tag("secure_keys", secure.all.keys.sorted().joinToString("|"))}",
                "db_exists=${ctx.getDatabasePath("fleet-file-index.db").exists()}",
                "last_success_present=${prefs.getLong("last_heartbeat_success_epoch_ms", 0L) > 0L}",
                "last_failure_present=${prefs.contains("last_heartbeat_failure")}",
                "prefs_present=${prefs.all.isNotEmpty()}",
            ).joinToString(" ")
            sendStatus(1, Bundle().apply {
                putString("case", "read_only_identity_snapshot")
                putString("outcome", "PASS")
                putString("snapshot", summary)
            })
            finish(Activity.RESULT_OK, Bundle())
        } catch (e: Throwable) {
            sendStatus(2, Bundle().apply {
                putString("case", "read_only_identity_snapshot")
                putString("outcome", "FAIL")
                putString("failure_type", e.javaClass.simpleName)
            })
            finish(Activity.RESULT_CANCELED, Bundle())
        }
    }
}
