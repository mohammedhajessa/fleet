package com.fleet.dpc.feature.commands

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject

/** Opening the settings resolves PackageManager before the setter's SecurityException catch. */
internal interface AppStateController {
    fun open(): AppEnabledSettings
}

internal interface AppEnabledSettings {
    fun set(packageName: String, desired: Int)
    fun get(packageName: String): Int
}

internal class SetAppEnabledCommandHandler(
    private val checkOwner: () -> Unit,
    private val requirePackage: (JSONObject) -> String,
    private val appState: AppStateController,
) : CommandHandler {
    override fun execute(payload: JSONObject, uuid: String) {
        checkOwner()
        val packageName = requirePackage(payload)
        val enable = payload.optBoolean("enabled", true)
        val pm = appState.open()

        val desired = if (enable) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        try {
            pm.set(packageName, desired)
        } catch (e: SecurityException) {
            error(
                "Android refused to ${if (enable) "enable" else "disable"} $packageName. " +
                    "Enabling and disabling apps requires device-owner status, and some " +
                    "preinstalled system apps cannot be changed: ${e.message}",
            )
        }
        val state = runCatching { pm.get(packageName) }.getOrNull()
        val isEnabled = state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        if (isEnabled != enable) {
            error(
                "could not ${if (enable) "enable" else "disable"} $packageName " +
                    "(device reports state ${state ?: "unknown"})",
            )
        }
    }
}

/** The only platform operations moved; DPM ownership and package validation stay in the facade. */
internal class AndroidAppStateController(private val context: Context) : AppStateController {
    override fun open(): AppEnabledSettings {
        val pm = context.packageManager
        return object : AppEnabledSettings {
            override fun set(packageName: String, desired: Int) {
                pm.setApplicationEnabledSetting(packageName, desired, PackageManager.DONT_KILL_APP)
            }

            override fun get(packageName: String): Int = pm.getApplicationEnabledSetting(packageName)
        }
    }
}
