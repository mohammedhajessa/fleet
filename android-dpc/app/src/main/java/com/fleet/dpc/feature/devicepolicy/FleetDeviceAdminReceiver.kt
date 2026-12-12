package com.fleet.dpc.feature.devicepolicy

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.os.UserManager
import android.util.Log
import com.fleet.dpc.feature.enrollment.EnrollmentService

/**
 * Device admin receiver for Fleet.
 *
 * Records Lock Task entry and exit, applies the owner restriction baseline when
 * the admin is enabled, and runs auto-enrollment and managed app installation
 * setup once profile provisioning completes.
 */
class FleetDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onLockTaskModeEntering(context: Context, intent: Intent, pkg: String) {
        // Do not take the controller lock: a background command awaits this callback.
        com.fleet.dpc.core.persistence.DpcConfig.storeKioskEnteredPackage(context, pkg)
    }

    /** Clears the recorded Lock Task package when the mode exits. */
    override fun onLockTaskModeExiting(context: Context, intent: Intent) {
        com.fleet.dpc.core.persistence.DpcConfig.storeKioskEnteredPackage(context, null)
    }

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        OwnerUserRestrictions.enforce(context)
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(context, FleetDeviceAdminReceiver::class.java)
        if (dpm.isProfileOwnerApp(context.packageName)) {
            try {
                dpm.setProfileEnabled(admin)
            } catch (e: Exception) {
                Log.w(TAG, "setProfileEnabled failed", e)
            }
        }
        // Auto-enroll runs first: a failure in later setup steps must never
        // prevent the device from connecting. A crash here (or in
        // configureAppInstallation) would lose the provisioning extras, and the
        // work-profile copy would show an empty enrollment form.
        try {
            handleProvisioningExtras(context, provisioningExtras(intent) ?: PersistableBundle())
        } catch (e: Exception) {
            Log.e(TAG, "auto-enroll failed during provisioning", e)
        }
        try {
            configureAppInstallation(context)
        } catch (e: Exception) {
            Log.w(TAG, "configureAppInstallation failed", e)
        }
    }

    /**
     * Starts auto-enrollment when the provisioning extras contain a server URL,
     * an enrollment token and a valid assignment target.
     */
    private fun handleProvisioningExtras(context: Context, extras: PersistableBundle) {
        val serverUrl = extras.getString("fleet_server_url")
        val token = extras.getString("enroll_token")
        val assignmentTo = extras.getString("assignment_to")
        if (
            serverUrl.isNullOrBlank() ||
            token.isNullOrBlank() ||
            com.fleet.dpc.feature.enrollment.EnrollmentAssignment.normalizeOrNull(assignmentTo) == null
        ) {
            Log.w(TAG, "incomplete provisioning extras, skipping auto-enroll")
            return
        }
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val mode = when {
            dpm.isDeviceOwnerApp(context.packageName) -> "device_owner"
            dpm.isProfileOwnerApp(context.packageName) -> "profile_owner"
            else -> return
        }
        EnrollmentService.start(
            context,
            serverUrl,
            token,
            com.fleet.dpc.feature.enrollment.EnrollmentAssignment.normalizeOrNull(assignmentTo)!!,
            mode,
        )
    }

    /**
     * Reads the admin extras bundle from the provisioning intent, using the
     * typed API on Android 13 and later.
     */
    @Suppress("DEPRECATION")
    private fun provisioningExtras(intent: Intent): PersistableBundle? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE,
                PersistableBundle::class.java,
            )
        } else {
            intent.getParcelableExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE)
        }
    }
}

/**
 * Clears the user restrictions that would block managed app installation, when
 * Fleet is the device or profile owner.
 */
fun configureAppInstallation(context: Context) {
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    if (!dpm.isDeviceOwnerApp(context.packageName) && !dpm.isProfileOwnerApp(context.packageName)) return
    try {
        appInstallRestrictions().forEach { restriction ->
            dpm.clearUserRestriction(adminComponent(context), restriction)
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "could not allow managed app installation", e)
    }
}

/** User restrictions that [configureAppInstallation] clears. */
internal fun appInstallRestrictions(): List<String> =
    listOf(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)

/** The `ComponentName` of [FleetDeviceAdminReceiver] for `context`. */
fun adminComponent(context: Context): ComponentName =
    ComponentName(context, FleetDeviceAdminReceiver::class.java)

/** Whether Fleet is the device owner app. */
fun isDeviceOwner(context: Context): Boolean {
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    return dpm.isDeviceOwnerApp(context.packageName)
}

private const val TAG = "FleetDpc"
