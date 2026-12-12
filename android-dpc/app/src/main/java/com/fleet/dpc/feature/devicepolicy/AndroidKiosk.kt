package com.fleet.dpc.feature.devicepolicy

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import com.fleet.dpc.core.persistence.DpcConfig
import org.json.JSONObject

/** One serialized controller behind existing command/profile/heartbeat paths. Call off main thread. */
internal object AndroidKiosk {
    @Synchronized fun command(context: Context, uuid: String, payload: JSONObject): JSONObject {
        try {
            val outcome = controller(context).command(uuid, payload)
            recordResult(context, uuid, "acknowledged", "")
            return outcome
        } catch (e: Exception) {
            runCatching { recordResult(context, uuid, "error", e.message.orEmpty(),
                (e as? KioskCommandTimingException)?.code ?: (e as? KioskOperationException)?.code ?: e.javaClass.simpleName) }
            throw e
        }
    }
    private fun recordResult(context: Context, uuid: String, status: String, error: String, code: String = "") {
        val journal = JSONObject(DpcConfig.kioskJournal(context))
        journal.put("last_result_uuid", uuid).put("last_result_status", status).put("last_result_error", error)
            .put("last_result_at", System.currentTimeMillis()).put("last_result_error_code", code)
        DpcConfig.storeKioskJournal(context, journal.toString())
    }
    @Synchronized fun profile(context: Context, policy: JSONObject) =
        controller(context).profile(KioskPolicy.parse(KioskPolicy.profile(policy)))
    @Synchronized fun matches(context: Context, policy: JSONObject) =
        controller(context).matches(KioskPolicy.parse(KioskPolicy.profile(policy)))
    @Synchronized fun recover(context: Context, reboot: Boolean = false) {
        // A damaged journal must fail closed without taking down enrollment/heartbeat/remote management.
        try { controller(context).recover(reboot) }
        catch (e: Exception) { android.util.Log.e("FleetKiosk", "kiosk recovery unavailable; retaining journal", e) }
    }
    @Synchronized fun report(context: Context): JSONObject = try {
        val result = controller(context).report()
        // Current foreground app is separate from the package that entered Lock Task.
        val active = runCatching {
            com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService.activeService.get()?.rootInActiveWindow?.let { root ->
                try { root.packageName?.toString() } finally { @Suppress("DEPRECATION") root.recycle() }
            }
        }.getOrNull()
        result.put("active_package", active ?: JSONObject.NULL)
        active?.let { name -> runCatching {
            result.put("active_application_name", context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(name, 0)))
        } }
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        result.put("capture_warning", if (dpm.getScreenCaptureDisabled(null))
            "Screen capture is disabled by policy; kiosk does not grant capture permission" else
            "Secure app windows may block capture; existing remote authorization and permissions still apply")
        result.optString("locked_package").takeIf { it.isNotBlank() && it != "null" }?.let {
            runCatching { result.put("application_name", context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(it, 0))) }
        }
        result
    } catch (e: Exception) { JSONObject().put("protocol", 1).put("confirmed", false).put("error", e.message) }

    private fun controller(context: Context) = KioskController(AndroidKioskPlatform(context.applicationContext))
}

private class AndroidKioskPlatform(private val context: Context) : KioskPlatform {
    private val detail = JSONObject()
    private val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val admin = ComponentName(context, FleetDeviceAdminReceiver::class.java)
    private val pm = context.packageManager
    override val now get() = System.currentTimeMillis()
    override val elapsed get() = android.os.SystemClock.elapsedRealtime()
    override fun diagnostics(): JSONObject = detail.put("device_id", DpcConfig.deviceIdentifier(context) ?: JSONObject.NULL)
        .put("device_owner_active", dpm.isDeviceOwnerApp(context.packageName))
        .put("admin_component", admin.flattenToShortString()).put("android_user", android.os.Process.myUserHandle().toString())
        .put("foreground_evidence_source", "accessibility_active_window")
    override val bootId get() = android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1).toLong()
    override fun load() = JSONObject(DpcConfig.kioskJournal(context))
    override fun save(value: JSONObject) = DpcConfig.storeKioskJournal(context, value.toString())
    override fun state() = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).lockTaskModeState
    override fun enteredPackage() = DpcConfig.kioskEnteredPackage(context)
    override fun clearAttribution() = DpcConfig.storeKioskEnteredPackage(context, null)
    override fun allowed(): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            throw UnsupportedOperationException("reading the kiosk allowlist requires Android API 26+")
        }
        return dpm.getLockTaskPackages(admin).toList()
    }
    override fun features() = if (Build.VERSION.SDK_INT >= 28) dpm.getLockTaskFeatures(admin) else 0
    override fun setAllowed(packages: List<String>) = dpm.setLockTaskPackages(admin, packages.toTypedArray())
    override fun setFeatures(features: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            throw UnsupportedOperationException("kiosk features require Android API 28+")
        }
        dpm.setLockTaskFeatures(admin, features)
    }
    override fun isLockTaskPermitted(packageName: String): Boolean =
        dpm.isLockTaskPermitted(packageName)
    override fun foregroundPackage(): String? = runCatching {
        com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService.activeService.get()?.rootInActiveWindow?.let { root ->
            try { root.packageName?.toString() } finally { @Suppress("DEPRECATION") root.recycle() }
        }
    }.getOrNull()
    override fun pause() = Thread.sleep(100)

    override fun preflight(policy: KioskPolicy?) {
        KioskSafety.authority(Build.VERSION.SDK_INT, dpm.isDeviceOwnerApp(context.packageName), state())
        if (policy == null) return
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val homePackage = pm.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        val packages = AndroidApplicationPolicyPlatform(context, dpm, admin).packages().associateBy { it.name }
        KioskSafety.launcher(policy, homePackage)
        for (name in policy.packages) {
            val facts = packages[name]
            if (name == policy.launcher) detail.put("package_installed", facts != null)
            if (facts == null) KioskSafety.target(name, null, false)
            val info = pm.getApplicationInfo(name, 0)
            val permittedHome = name == policy.launcher && policy.features and 4 != 0 && homePackage == name
            val launch = launchIntent(name, permittedHome)
            val activity = launch?.let { pm.resolveActivity(it, 0)?.activityInfo }
            // On API 28, use the effective package state, not only this admin's policy.
            fun suspended() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                pm.isPackageSuspended(name)
            } else {
                (info.flags and android.content.pm.ApplicationInfo.FLAG_SUSPENDED) != 0
            }
            if (name == policy.launcher) detail.put("package_enabled", info.enabled && !dpm.isApplicationHidden(admin, name) && !suspended())
                .put("package_launchable", activity?.let { it.enabled && it.exported } == true)
                .put("launch_component", activity?.let { ComponentName(it.packageName, it.name).flattenToShortString() })
            // An existing default HOME is the only exception, only when explicitly requested.
            KioskSafety.target(name, KioskTarget(info.enabled, dpm.isApplicationHidden(admin, name), suspended(),
                launch != null, activity?.let { it.enabled && it.exported } == true, checkNotNull(facts).protectionReasons), permittedHome)
        }
    }

    override fun launch(packageName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            throw UnsupportedOperationException("launching kiosk mode requires Android API 28+")
        }
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val defaultHome = pm.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        val launch = launchIntent(packageName, features() and 4 != 0 && defaultHome == packageName)
            ?: error("kiosk target is no longer launchable")
        // CLEAR_TASK avoids delivering to an existing unlocked task and mistaking it for a new lock.
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        detail.put("launch_intent", launch.toUri(0)).put("launch_flags", launch.flags)
            .put("lock_task_launch_enabled", true)
            .put("foreground_activity", JSONObject.NULL) // Public APIs do not expose another app's task activity.
        context.startActivity(launch, ActivityOptions.makeBasic().setLockTaskEnabled(true).toBundle())
        android.util.Log.i("FleetKiosk", "Launched $packageName with setLockTaskEnabled(true). " +
            "Launch intent: ${launch.component}. isLockTaskPermitted: ${isLockTaskPermitted(packageName)}")
    }
    private fun launchIntent(packageName: String, home: Boolean): Intent? {
        if (!home) return pm.getLaunchIntentForPackage(packageName)
        // Stock HOME activities often intentionally have no CATEGORY_LAUNCHER entry.
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(packageName)
        val activity = pm.resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
        return intent.setComponent(ComponentName(activity.packageName, activity.name))
    }
    override fun home() {
        context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
