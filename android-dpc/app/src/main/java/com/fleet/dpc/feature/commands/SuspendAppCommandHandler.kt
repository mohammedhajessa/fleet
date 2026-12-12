package com.fleet.dpc.feature.commands

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject

/** Only the platform operations used by the legacy set_app_suspended command. */
internal interface AppSuspension {
    val sdkInt: Int
    fun setSuspended(packageName: String, suspended: Boolean)
    /** Null if Android will not let the DPC inspect the resulting state. */
    fun isSuspended(packageName: String): Boolean?
}

internal class SuspendAppCommandHandler(
    private val checkOwner: () -> Unit,
    private val requirePackage: (JSONObject) -> String,
    private val suspension: AppSuspension,
) : CommandHandler {
    override fun execute(payload: JSONObject, uuid: String) {
        checkOwner()
        if (suspension.sdkInt < Build.VERSION_CODES.N) {
            error("suspending apps requires Android 7.0 or newer")
        }
        val packageName = requirePackage(payload)
        val suspend = payload.optBoolean("suspended", true)

        suspension.setSuspended(packageName, suspend)
        val actuallySuspended = suspension.isSuspended(packageName)
        if (actuallySuspended != null && actuallySuspended != suspend) {
            error("could not ${if (suspend) "suspend" else "unsuspend"} $packageName on this device")
        }
    }
}

/** Reuses the facade's DPM/admin and leaves package/policy/session ownership where it was. */
internal class AndroidAppSuspension(
    private val context: Context,
    private val dpm: DevicePolicyManager,
    private val admin: ComponentName,
) : AppSuspension {
    override val sdkInt: Int get() = Build.VERSION.SDK_INT

    @Suppress("DEPRECATION")
    override fun setSuspended(packageName: String, suspended: Boolean) {
        check(dpm.setPackagesSuspended(admin, arrayOf(packageName), suspended).isEmpty()) {
            "Android refused the package suspension change"
        }
    }

    override fun isSuspended(packageName: String): Boolean? = runCatching {
        val info = context.packageManager.getApplicationInfo(
            packageName,
            PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES,
        )
        (info.flags and android.content.pm.ApplicationInfo.FLAG_SUSPENDED) != 0
    }.getOrNull()
}
