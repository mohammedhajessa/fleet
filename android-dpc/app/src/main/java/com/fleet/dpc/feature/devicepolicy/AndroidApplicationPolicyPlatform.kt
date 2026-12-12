package com.fleet.dpc.feature.devicepolicy

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.commands.AndroidAppSuspension
import org.json.JSONArray
import org.json.JSONObject

/** Uses the same DPM and suspension facade as the existing app commands. Never toggles launcher components. */
internal class AndroidApplicationPolicyPlatform(
    private val context: Context,
    private val dpm: DevicePolicyManager,
    private val admin: ComponentName,
) : ApplicationPolicyPlatform {
    private val pm = context.packageManager
    private val users = context.getSystemService(Context.USER_SERVICE) as UserManager
    private val suspension = AndroidAppSuspension(context, dpm, admin)
    override val apiLevel: Int get() = Build.VERSION.SDK_INT
    override val deviceOwner: Boolean get() = dpm.isDeviceOwnerApp(context.packageName)
    private val flags = PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
    private val knownBrowsers = setOf("com.android.chrome", "com.brave.browser")

    override fun packages(): List<PolicyPackage> {
        fun handlers(intent: Intent) = pm.queryIntentActivities(intent, flags).map { it.activityInfo.packageName }.toSet()
        fun browserHandlers(scheme: String) = pm.queryIntentActivities(
            Intent(Intent.ACTION_VIEW, Uri.parse("$scheme://example.org")).addCategory(Intent.CATEGORY_BROWSABLE), flags or PackageManager.GET_RESOLVED_FILTER)
            .filter { it.filter?.let { filter -> filter.hasDataScheme(scheme) && filter.countDataAuthorities() == 0 } == true }
            .map { it.activityInfo.packageName }.toSet()
        val prior = load("fleetDpcBrowserPolicy")
        val priorBrowsers = (0 until prior.length()).map { prior.getJSONObject(it) }.filter {
            it.optString("kind") in setOf("hidden", "suspended", "chromeConfiguration")
        }.map { it.getString("target") }
        val installed = pm.getInstalledApplications(flags).filter { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }
        val browsers = browserHandlers("https") + browserHandlers("http") + priorBrowsers +
            knownBrowsers.filter { name -> installed.any { it.packageName == name } }
        val home = handlers(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        val input = (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .enabledInputMethodList.map { it.packageName }.toSet()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val vpnActive = connectivity.allNetworks.any {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        val alwaysOnVpn = dpm.getAlwaysOnVpnPackage(admin)
        // Public APIs do not identify every running VPN's owning UID. When any VPN is
        // active, conservatively protect all declared providers; otherwise a passive
        // browser VPN feature must not be mistaken for the management transport.
        val vpn = if (vpnActive) pm.queryIntentServices(Intent("android.net.VpnService"), flags)
            .map { it.serviceInfo.packageName }.toSet() else emptySet()
        val recovery = (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .map { it.resolveInfo.serviceInfo.packageName }.toSet()
        val admins = dpm.activeAdmins.orEmpty().map { it.packageName }
        return installed.map { info ->
            val system = info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val browser = info.packageName in browsers || info.packageName in knownBrowsers
            val reasons = PackagePolicyProtection.reasons(
                managementPackage = info.packageName == context.packageName,
                androidPackage = info.packageName == "android",
                managementUid = info.uid == context.applicationInfo.uid,
                persistent = info.flags and ApplicationInfo.FLAG_PERSISTENT != 0,
                nonBrowserSystem = system && !browser,
                home = info.packageName in home,
                enabledInputMethod = info.packageName in input,
                activeVpnProvider = info.packageName == alwaysOnVpn || info.packageName in vpn,
                activeAdmin = info.packageName in admins,
                enabledAccessibility = info.packageName in recovery,
            )
            PolicyPackage(info.packageName, system, browser, reasons.isNotEmpty(), reasons)
        }
    }

    override fun load(field: String) = JSONArray(DpcConfig.applicationPolicyJournal(context, field) ?: "[]")
    override fun save(field: String, controls: JSONArray) = DpcConfig.storeApplicationPolicyJournal(context, field, controls.toString())
    override fun browserVersion(packageName: String): BrowserPackageVersion? = try {
        val info = pm.getPackageInfo(packageName, flags)
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        BrowserPackageVersion(info.versionName, code)
    } catch (_: PackageManager.NameNotFoundException) { null }

    override fun read(control: JSONObject): Any {
        val target = control.getString("target")
        return when (control.getString("kind")) {
            "hidden" -> dpm.isApplicationHidden(admin, target)
            "suspended" -> {
                val own = dpm.isPackageSuspended(admin, target)
                val effective = suspension.isSuspended(target) ?: throw UnsupportedOperationException("Android cannot read package suspension")
                check(own == effective) { "package suspension read-back conflicts with effective state" }
                effective
            }
            "uninstallBlocked" -> dpm.isUninstallBlocked(admin, target)
            "restriction" -> {
                val own = dpm.getUserRestrictions(admin).getBoolean(target)
                check(own == users.hasUserRestriction(target)) { "another administrator/base restriction prevents policy verification: $target" }
                own
            }
            "managedInstallations" -> DpcConfig.managedInstallationsEnabled(context)
            "permissionPolicy" -> dpm.getPermissionPolicy(admin)
            "permission" -> {
                val permission = control.getString("permission")
                val state = dpm.getPermissionGrantState(admin, target, permission)
                if (state != DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT) {
                    val granted = pm.checkPermission(permission, target) == PackageManager.PERMISSION_GRANTED
                    check(granted == (state == DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)) {
                        "runtime permission grant state conflicts with the effective permission"
                    }
                }
                state
            }
            "chromeConfiguration" -> {
                val bundle = dpm.getApplicationRestrictions(admin, target)
                JSONObject().apply {
                    for (key in ManagedApplicationPolicies.chromeKeys) put(key, when (val value = bundle.get(key)) {
                        is Array<*> -> JSONArray(value.toList())
                        null -> JSONObject.NULL
                        is String, is Int, is Boolean -> value
                        else -> throw UnsupportedOperationException("existing Chrome configuration type cannot be safely restored")
                    })
                }
            }
            else -> error("unknown application control")
        }
    }

    override fun write(control: JSONObject, value: Any) {
        val target = control.getString("target")
        // Recheck at mutation time: the launcher/VPN/admin roles can change since planning.
        if (control.getString("kind") in setOf("hidden", "suspended", "uninstallBlocked", "permission", "chromeConfiguration")) {
            val info = packages().firstOrNull { it.name == target }
                ?: throw UnsupportedOperationException("policy package is no longer installed")
            require(!info.protected) { "refusing to change protected package: $target (${info.protectionReasons.joinToString()})" }
        }
        when (control.getString("kind")) {
            "hidden" -> check(dpm.setApplicationHidden(admin, target, value as Boolean)) { "Android rejected application visibility change" }
            "suspended" -> suspension.setSuspended(target, value as Boolean)
            "uninstallBlocked" -> dpm.setUninstallBlocked(admin, target, value as Boolean)
            "restriction" -> if (value as Boolean) dpm.addUserRestriction(admin, target) else dpm.clearUserRestriction(admin, target)
            "managedInstallations" -> DpcConfig.setManagedInstallationsEnabled(context, value as Boolean)
            "permissionPolicy" -> dpm.setPermissionPolicy(admin, (value as Number).toInt())
            "permission" -> {
                val permission = control.getString("permission")
                val info = try { pm.getPermissionInfo(permission, 0) } catch (_: PackageManager.NameNotFoundException) {
                    throw UnsupportedOperationException("permission is not defined on this Android version")
                }
                val requested = pm.getPackageInfo(target, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
                if (info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE != PermissionInfo.PROTECTION_DANGEROUS || permission !in requested ||
                    pm.getApplicationInfo(target, flags).targetSdkVersion < 23) {
                    throw UnsupportedOperationException("only requested runtime dangerous permissions on API-23-targeted apps are supported; no special/signature privilege grants")
                }
                if (!dpm.setPermissionGrantState(admin, target, permission, (value as Number).toInt())) {
                    throw UnsupportedOperationException("Android declined this permission grant state (restricted/sensor permission or platform limit)")
                }
            }
            "chromeConfiguration" -> {
                val config = value as JSONObject
                val bundle = Bundle(dpm.getApplicationRestrictions(admin, target))
                for (key in ManagedApplicationPolicies.chromeKeys) {
                    when (val entry = config.get(key)) {
                        JSONObject.NULL -> bundle.remove(key)
                        is JSONArray -> bundle.putStringArray(key, (0 until entry.length()).map { entry.getString(it) }.toTypedArray())
                        is Number -> bundle.putInt(key, entry.toInt())
                        is String -> bundle.putString(key, entry)
                        is Boolean -> bundle.putBoolean(key, entry)
                        else -> throw UnsupportedOperationException("unexpected existing Chrome configuration type")
                    }
                }
                dpm.setApplicationRestrictions(admin, target, bundle)
            }
            else -> error("unknown application control")
        }
    }
}
