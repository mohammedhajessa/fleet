package com.fleet.dpc.feature.devicepolicy

/** A declared optional service is not proof that it currently provides management/recovery. */
internal object PackagePolicyProtection {
    fun reasons(
        managementPackage: Boolean = false,
        androidPackage: Boolean = false,
        managementUid: Boolean = false,
        persistent: Boolean = false,
        nonBrowserSystem: Boolean = false,
        home: Boolean = false,
        enabledInputMethod: Boolean = false,
        activeVpnProvider: Boolean = false,
        activeAdmin: Boolean = false,
        enabledAccessibility: Boolean = false,
    ): Set<String> = linkedSetOf<String>().apply {
        if (managementPackage) add("fleet_dpc")
        if (androidPackage) add("android_system")
        if (managementUid) add("management_shared_uid")
        if (persistent) add("persistent_system_component")
        if (nonBrowserSystem) add("non_browser_system_package")
        if (home) add("home_launcher")
        if (enabledInputMethod) add("enabled_input_method")
        if (activeVpnProvider) add("active_or_always_on_vpn_provider")
        if (activeAdmin) add("active_device_admin")
        if (enabledAccessibility) add("enabled_accessibility_recovery_service")
    }
}
