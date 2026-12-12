package com.fleet.dpc.feature.devicepolicy

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.Build
import android.os.UserManager
import com.fleet.dpc.feature.configuration.BrowserAppPolicySchema
import com.fleet.dpc.feature.configuration.KeyguardFeatures
import com.fleet.dpc.feature.configuration.PolicySchema
import org.json.JSONObject

/** Read back DevicePolicyManager state before a profile result claims verification. */
internal object PolicyVerification {
    fun verify(dpm: DevicePolicyManager, admin: ComponentName, policy: JSONObject?, userManager: UserManager,
        applications: ManagedApplicationPolicies? = null, lockTaskState: (() -> Int)? = null,
        allowUnverifiedBrowser: Boolean = false, kioskVerification: ((JSONObject) -> Boolean)? = null) {
        val p = policy ?: return
        for (key in p.keys()) {
            val matches = when (key) {
                in BrowserAppPolicySchema.fields -> {
                    val observation = checkNotNull(applications) { "application policy read-back is unavailable" }.verify(key, p.getJSONObject(key),p)
                    check(allowUnverifiedBrowser || observation.optJSONObject("browser")?.optString("enforcement") != "unverified") {
                        "browser enforcement is not independently verified"
                    }
                    true
                }
                "maximumTimeToLock" -> dpm.getMaximumTimeToLock(admin) == PolicySchema.parseMaximumTimeToLock(p.get(key))
                "cameraDisabled" -> ProfileRestrictions.matches(p.getBoolean(key),
                    dpm.getCameraDisabled(admin), dpm.getCameraDisabled(null))
                "screenCaptureDisabled" -> dpm.getScreenCaptureDisabled(admin) == p.getBoolean(key)
                "keyguardDisabledFeatures" -> dpm.getKeyguardDisabledFeatures(admin) == KeyguardFeatures.parse(p.get(key))
                "statusBarDisabled" -> statusBarDisabled(dpm) == p.getBoolean(key)
                "passwordExpirationTimeout" -> dpm.getPasswordExpirationTimeout(admin) == p.getLong(key)
                "bluetoothContactSharingDisabled" -> dpm.getBluetoothContactSharingDisabled(admin) == p.getBoolean(key)
                "autoTimeRequired" -> dpm.getAutoTimeRequired() == p.getBoolean(key)
                UsbPolicy.FILE_TRANSFER, UsbPolicy.DATA_SIGNALING -> UsbPolicy.matches(key, p.getBoolean(key),
                    AndroidUsbPolicyPlatform(dpm, admin, userManager))
                "fleetDpcDebuggingDisabled" -> ProfileRestrictions.key("fleetDpcDebuggingDisabled", Build.VERSION.SDK_INT, dpm.isDeviceOwnerApp(admin.packageName))!!.let {
                    ProfileRestrictions.matches(p.getBoolean(key), restriction(dpm, admin, it),
                        userManager.hasUserRestriction(it))
                }
                "dataRoamingDisabled" -> restriction(dpm, admin, UserManager.DISALLOW_DATA_ROAMING) == p.getBoolean(key)
                "smsDisabled" -> restriction(dpm, admin, UserManager.DISALLOW_SMS) == p.getBoolean(key)
                "wifiConfigDisabled" -> restriction(dpm, admin, UserManager.DISALLOW_CONFIG_WIFI) == p.getBoolean(key)
                "bluetoothConfigDisabled" -> restriction(dpm, admin, UserManager.DISALLOW_CONFIG_BLUETOOTH) == p.getBoolean(key)
                "bluetoothDisabled", "setWallpaperDisabled", "funDisabled", "factoryResetDisabled", "networkResetDisabled", "fleetDpcAppsControlDisabled" ->
                    ProfileRestrictions.key(key, Build.VERSION.SDK_INT, dpm.isDeviceOwnerApp(admin.packageName))!!.let {
                        ProfileRestrictions.matches(p.getBoolean(key), restriction(dpm, admin, it),
                            userManager.hasUserRestriction(it))
                    }
                "passwordRequirements" -> password(dpm, admin, p.getJSONObject(key))
                "passwordPolicies" -> passwordPolicies(dpm, admin, p.getJSONArray(key).getJSONObject(0))
                "fleetDpcApplications" -> {
                    val apps = p.getJSONArray(key)
                    (0 until apps.length()).all { i ->
                        val app = apps.getJSONObject(i)
                        dpm.isApplicationHidden(admin, app.getString("packageName")) == app.getBoolean("hidden")
                    }
                }
                "fleetDpcKiosk" -> {
                    if (Build.VERSION.SDK_INT < 28) throw UnsupportedOperationException("verified browser kiosk requires Android API 28+")
                    checkNotNull(kioskVerification) { "package-attributed kiosk verification is unavailable" }(p.getJSONObject(key))
                }
                else -> false
            }
            check(matches) { "policy field $key was not verified on the device" }
        }
    }

    internal fun kioskMatches(expected: List<String>, allowed: List<String>, state: Int): Boolean =
        expected == allowed && state == if (expected.isEmpty()) ActivityManager.LOCK_TASK_MODE_NONE else ActivityManager.LOCK_TASK_MODE_LOCKED

    // Null means there is no public read-back API, not that the status bar is enabled.
    fun statusBarDisabled(dpm: DevicePolicyManager): Boolean? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) dpm.isStatusBarDisabled else null

    fun applyStatusBar(set: () -> Boolean) {
        check(set()) { "Android rejected the status bar setting" }
    }

    fun observed(dpm: DevicePolicyManager, admin: ComponentName, setting: String, userManager: UserManager): Any? = when (setting) {
        UsbPolicy.FILE_TRANSFER, UsbPolicy.DATA_SIGNALING -> UsbPolicy.observed(setting,
            AndroidUsbPolicyPlatform(dpm, admin, userManager))
        "cameraDisabled" -> dpm.getCameraDisabled(null)
        "bluetoothDisabled", "setWallpaperDisabled", "funDisabled", "fleetDpcDebuggingDisabled", "factoryResetDisabled", "networkResetDisabled", "fleetDpcAppsControlDisabled" ->
            userManager.hasUserRestriction(ProfileRestrictions.key(setting, Build.VERSION.SDK_INT,
                dpm.isDeviceOwnerApp(admin.packageName))!!)
        else -> null
    }

    private fun restriction(dpm: DevicePolicyManager, admin: ComponentName, key: String): Boolean =
        dpm.getUserRestrictions(admin).getBoolean(key)

    private fun password(dpm: DevicePolicyManager, admin: ComponentName, p: JSONObject): Boolean =
        ProfilePasswordRequirements.matches(p, AndroidProfilePasswordPlatform(dpm, admin))

    private fun passwordPolicies(dpm: DevicePolicyManager, admin: ComponentName, p: JSONObject): Boolean {
        for (key in p.keys()) {
            val matches = when (key) {
                "passwordScope" -> p.getString(key) == "SCOPE_DEVICE"
                "passwordQuality" -> {
                    val quality = p.getString(key)
                    if (Build.VERSION.SDK_INT >= 31) {
                        dpm.requiredPasswordComplexity == when (quality) {
                            "COMPLEXITY_HIGH" -> DevicePolicyManager.PASSWORD_COMPLEXITY_HIGH
                            "COMPLEXITY_MEDIUM" -> DevicePolicyManager.PASSWORD_COMPLEXITY_MEDIUM
                            "COMPLEXITY_LOW" -> DevicePolicyManager.PASSWORD_COMPLEXITY_LOW
                            else -> DevicePolicyManager.PASSWORD_COMPLEXITY_NONE
                        }
                    } else {
                        dpm.getPasswordQuality(admin) == when (quality) {
                            "COMPLEXITY_HIGH" -> DevicePolicyManager.PASSWORD_QUALITY_ALPHANUMERIC
                            "COMPLEXITY_MEDIUM" -> DevicePolicyManager.PASSWORD_QUALITY_NUMERIC_COMPLEX
                            "COMPLEXITY_LOW" -> DevicePolicyManager.PASSWORD_QUALITY_SOMETHING
                            else -> DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED
                        }
                    }
                }
                "minimumPasswordLength" -> ProfilePasswordRequirements.matches(
                    JSONObject().put("passwordMinimumLength", p.getInt(key)), AndroidProfilePasswordPlatform(dpm, admin))
                "maximumPasswordsForWipe" -> dpm.getMaximumFailedPasswordsForWipe(admin) == p.getInt(key)
                "passwordExpirationTimeout" -> dpm.getPasswordExpirationTimeout(admin) == p.getLong(key)
                "passwordHistoryLength" -> dpm.getPasswordHistoryLength(admin) == p.getInt(key)
                else -> false
            }
            if (!matches) return false
        }
        return true
    }
}
