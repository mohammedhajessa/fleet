package com.fleet.dpc.feature.devicepolicy

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Source wiring checks complement pure decision tests; they are NOT OEM runtime acceptance. */
class ResetGuardWiringTest {
    private fun source(path: String): String = listOf(File("src/main/$path"), File("app/src/main/$path"))
        .first { it.isFile }.readText()
    private val base = "java/com/fleet/dpc/feature/"

    @Test fun accessibilityDispatchesTheGuardWithoutChangingPullBasedCapture() {
        val service = source(base + "remotecontrol/FleetAccessibilityService.kt")
        assertTrue(service.contains("resetPreferencesGuard.onEvent(event)"))
        assertTrue(service.contains("fun takeScreenshotOutcome()"))
        assertTrue(service.contains("fun dispatchGesture("))
    }

    @Test fun adapterUsesOnlySafeNodeClicksWithNoGlobalNavigationOrPolicySetters() {
        val adapter = source(base + "devicepolicy/AndroidResetAppPreferencesGuard.kt")
        assertTrue(adapter.contains("cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK)"))
        for (forbidden in listOf("performGlobalAction", "startActivity(", "dispatchGesture(", "addUserRestriction(",
                "clearUserRestriction(", "setPermissionGrantState(", "setPackagesSuspended(", "setApplicationHidden(", "setLockTask")) {
            assertFalse(forbidden, adapter.contains(forbidden))
        }
    }

    @Test fun adapterRechecksLiveWindowPolicyAndNodeBeforeAction() {
        val adapter = source(base + "devicepolicy/AndroidResetAppPreferencesGuard.kt")
        assertTrue(adapter.contains("ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP"))
        assertTrue(adapter.contains("window.windowId != event.windowId"))
        assertTrue(adapter.contains("current.windowId != previous.windowId"))
        assertTrue(adapter.contains("if (!policy(service).active)"))
        assertTrue(adapter.contains("if (!cancel.refresh())"))
        assertTrue(adapter.contains("if (describe(cancel) != current.nodes[index])"))
        assertTrue(adapter.contains("it.recycle()"))
    }

    @Test fun guardDoesNotPersistOrTransmitScreenContentsOrInventNewPolicyFields() {
        val adapter = source(base + "devicepolicy/AndroidResetAppPreferencesGuard.kt")
        assertTrue(adapter.contains("private const val FIELD = \"fleetDpcAppsControlDisabled\""))
        assertTrue(adapter.contains("JSONObject(it).opt(FIELD) as? Boolean"))
        for (forbidden in listOf("DpcApi", "okhttp", "storeManagedConfig", "storeVerifiedConfig", "http://", "https://")) {
            assertFalse(forbidden, adapter.contains(forbidden))
        }
    }

    @Test fun appAndAccessibilityDescriptionDiscloseBestEffortLimits() {
        val strings = source("res/values/strings.xml")
        assertTrue(source(base + "main/MainActivity.kt").contains("AndroidResetAppPreferencesGuard.statusText(this)"))
        assertTrue(strings.contains("recognized English confirmation dialogs only"))
        assertTrue(strings.contains("Reset prevention is not verified"))
        assertTrue(strings.contains("Fleet accessibility is not connected"))
        assertTrue(strings.contains("This extra protection is best-effort, not guaranteed"))
    }
}
