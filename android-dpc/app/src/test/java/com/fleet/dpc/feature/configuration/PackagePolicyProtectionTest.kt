package com.fleet.dpc.feature.configuration

import com.fleet.dpc.feature.devicepolicy.PackagePolicyProtection
import com.fleet.dpc.feature.devicepolicy.PolicyPackage
import org.junit.Assert.*
import org.junit.Test

class PackagePolicyProtectionTest {
    @Test fun passiveBrowserServicesDoNotMakeAnOrdinaryBrowserProtected() {
        // An installed browser may declare a VPN or Accessibility service without
        // either being enabled. Service declarations are not active-role evidence.
        val reasons = PackagePolicyProtection.reasons()
        val brave = PolicyPackage("com.brave.browser", false, true, reasons.isNotEmpty(), reasons)
        assertFalse(brave.protected)
        assertTrue(brave.protectionReasons.isEmpty())
    }

    @Test fun activeVpnAndAlwaysOnVpnRemainProtectedEvenForKnownBrowsers() {
        assertEquals(setOf("active_or_always_on_vpn_provider"),
            PackagePolicyProtection.reasons(activeVpnProvider = true))
    }

    @Test fun enabledRecoveryAndInputServicesRemainProtected() {
        assertEquals(setOf("enabled_accessibility_recovery_service"),
            PackagePolicyProtection.reasons(enabledAccessibility = true))
        assertEquals(setOf("enabled_input_method"),
            PackagePolicyProtection.reasons(enabledInputMethod = true))
    }

    @Test fun browserIdentityNeverExemptsRealSystemOrManagementRoles() {
        assertEquals(setOf("fleet_dpc"), PackagePolicyProtection.reasons(managementPackage = true))
        assertEquals(setOf("android_system"), PackagePolicyProtection.reasons(androidPackage = true))
        assertEquals(setOf("management_shared_uid"), PackagePolicyProtection.reasons(managementUid = true))
        assertEquals(setOf("persistent_system_component"), PackagePolicyProtection.reasons(persistent = true))
        assertEquals(setOf("home_launcher"), PackagePolicyProtection.reasons(home = true))
        assertEquals(setOf("active_device_admin"), PackagePolicyProtection.reasons(activeAdmin = true))
        assertEquals(setOf("non_browser_system_package"), PackagePolicyProtection.reasons(nonBrowserSystem = true))
    }

    @Test fun allReasonsAreRetainedForAnActionableDiagnostic() {
        assertEquals(setOf("active_device_admin", "active_or_always_on_vpn_provider"),
            PackagePolicyProtection.reasons(activeAdmin = true, activeVpnProvider = true))
    }
}
