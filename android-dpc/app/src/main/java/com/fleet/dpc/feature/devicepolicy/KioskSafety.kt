package com.fleet.dpc.feature.devicepolicy

/** Facts from public Android APIs, separated so the actual safety rules run in JVM tests. */
internal data class KioskTarget(val enabled: Boolean = true, val hidden: Boolean = false,
    val suspended: Boolean = false, val launchable: Boolean = true, val accessible: Boolean = true,
    val protectionReasons: Set<String> = emptySet())

internal object KioskSafety {
    fun authority(api: Int, deviceOwner: Boolean, state: Int) {
        check(api >= 28) { "verified kiosk requires Android 9 / API28 or later" }
        if (!deviceOwner) throw KioskOperationException("kiosk_device_owner_unavailable", "kiosk requires Device Owner")
        check(state != 2) { "Screen Pinning is not managed Lock Task" }
    }
    fun target(name: String, target: KioskTarget?, permittedHome: Boolean) {
        val t = target ?: throw KioskOperationException("kiosk_package_missing", "$name is not installed")
        if (!t.enabled || t.hidden || t.suspended) throw KioskOperationException("kiosk_package_disabled", "$name is disabled, hidden or suspended")
        if (!t.launchable) throw KioskOperationException("kiosk_package_not_launchable", "$name has no launchable activity")
        check(t.accessible) { "$name launch activity is inaccessible" }
        val reasons = if (permittedHome) t.protectionReasons - setOf("home_launcher", "non_browser_system_package") else t.protectionReasons
        check(reasons.isEmpty()) { "critical kiosk target $name: ${reasons.joinToString()}" }
    }
    fun launcher(policy: KioskPolicy, defaultHome: String?) {
        if (policy.features and 4 != 0) check(defaultHome == policy.launcher) {
            "Home requires the selected launcher to be the device's existing default HOME; configure it before kiosk"
        }
    }
}
