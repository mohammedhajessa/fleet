package com.fleet.dpc.feature.devicepolicy

import org.junit.Assert.*
import org.junit.Test

class KioskSafetyTest {
    private fun denied(block: () -> Unit) { try { block(); fail("unsafe target accepted") } catch (_: IllegalStateException) { } }
    @Test fun supportedDeviceOwnerCanUseManagedLockTask() = KioskSafety.authority(28, true, 1)
    @Test fun unsupportedApiRejected() = denied { KioskSafety.authority(27, true, 0) }
    @Test fun profileOwnerIsNotDeviceOwner() = denied { KioskSafety.authority(34, false, 0) }
    @Test fun screenPinningRejected() = denied { KioskSafety.authority(34, true, 2) }
    @Test fun ordinaryLaunchableAppAllowed() = KioskSafety.target("com.brave.browser", KioskTarget(), false)
    @Test fun missingApplicationRejected() = denied { KioskSafety.target("com.missing.app", null, false) }
    @Test fun disabledApplicationRejected() = denied { KioskSafety.target("com.example.app", KioskTarget(enabled=false), false) }
    @Test fun hiddenApplicationRejected() = denied { KioskSafety.target("com.example.app", KioskTarget(hidden=true), false) }
    @Test fun suspendedApplicationRejected() = denied { KioskSafety.target("com.example.app", KioskTarget(suspended=true), false) }
    @Test fun nonLaunchableApplicationRejected() = denied { KioskSafety.target("com.example.app", KioskTarget(launchable=false), false) }
    @Test fun nonExportedOrDisabledActivityRejected() = denied { KioskSafety.target("com.example.app", KioskTarget(accessible=false), false) }
    @Test fun existingSystemHomeIsNarrowlyPermitted() = KioskSafety.target("com.example.home", KioskTarget(protectionReasons=setOf("home_launcher","non_browser_system_package")), true)
    @Test fun ordinaryAppCannotBypassSystemHomeProtection() = denied { KioskSafety.target("com.example.home", KioskTarget(protectionReasons=setOf("home_launcher")), false) }
    @Test fun homeExceptionNeverBypassesManagementTransportProtection() {
        for (reason in listOf("fleet_dpc","management_shared_uid","persistent_system_component","active_or_always_on_vpn_provider","active_device_admin","enabled_accessibility_recovery_service","enabled_input_method"))
            denied { KioskSafety.target("com.example.home", KioskTarget(protectionReasons=setOf("home_launcher","non_browser_system_package",reason)), true) }
    }
    @Test fun arbitraryHomeReplacementRejected() = denied { KioskSafety.launcher(KioskPolicy(listOf("com.example.home","com.brave.browser"),"com.example.home",4), "com.original.home") }
}
