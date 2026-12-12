package com.fleet.dpc.feature.devicepolicy

import android.os.UserManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerUserRestrictionsTest {
    private class Platform(
        override val apiLevel: Int = 34,
        override val deviceOwner: Boolean = true,
    ) : OwnerUserRestrictionPlatform {
        val restrictions = mutableSetOf<String>()
        val writes = mutableListOf<String>()
        var logout = true
        var rejected: String? = null
        var ignoreRestriction: String? = null
        var ignoreLogout = false
        override fun hasRestriction(key: String) = key in restrictions
        override fun addRestriction(key: String) {
            writes.add(key)
            if (key == rejected) throw SecurityException("platform refused this setting")
            if (key != ignoreRestriction) restrictions.add(key)
        }
        override fun logoutEnabled(): Boolean {
            check(apiLevel >= 28) { "logout API unavailable" }
            return logout
        }
        override fun disableLogout() {
            check(apiLevel >= 28) { "logout API unavailable" }
            writes.add("logout:false")
            if (!ignoreLogout) logout = false
        }
    }

    @Test fun ownerGetsAllThreeRestrictionsOnAndroid9AndLater() {
        for (api in listOf(28, 29, 34)) {
            val platform = Platform(apiLevel = api)
            val result = OwnerUserRestrictions.enforce(platform)
            assertTrue(result.fullyEnforced)
            assertEquals(setOf(UserManager.DISALLOW_ADD_USER, UserManager.DISALLOW_USER_SWITCH), platform.restrictions)
            assertFalse(platform.logout)
            assertEquals(listOf(UserManager.DISALLOW_ADD_USER, UserManager.DISALLOW_USER_SWITCH, "logout:false"), platform.writes)
        }
    }

    @Test fun profileOwnerAndUnmanagedDevicesAreNeverMutated() {
        val platform = Platform(deviceOwner = false)
        val result = OwnerUserRestrictions.enforce(platform)
        assertFalse(result.applicable)
        assertFalse(result.fullyEnforced)
        assertTrue(platform.writes.isEmpty())
        assertTrue(platform.restrictions.isEmpty())
        assertTrue(platform.logout)
    }

    @Test fun oldAndroidAppliesAddUserOnlyAndReportsTheUnsupportedControls() {
        for (api in listOf(24, 25, 26, 27)) {
            val platform = Platform(apiLevel = api)
            val result = OwnerUserRestrictions.enforce(platform)
            assertTrue(result.applicable)
            assertFalse(result.fullyEnforced)
            assertEquals(listOf("DISALLOW_USER_SWITCH", "setLogoutEnabled(false)"), result.unsupported)
            assertEquals(listOf(UserManager.DISALLOW_ADD_USER), platform.writes)
        }
    }

    @Test fun repeatedEnforcementIsIdempotentAndKeepsUnrelatedRestrictions() {
        val platform = Platform().apply { restrictions.add("unrelated-existing-policy") }
        assertTrue(OwnerUserRestrictions.enforce(platform).fullyEnforced)
        platform.writes.clear()
        repeat(3) { assertTrue(OwnerUserRestrictions.enforce(platform).fullyEnforced) }
        assertTrue(platform.writes.isEmpty())
        assertTrue("unrelated-existing-policy" in platform.restrictions)
    }

    @Test fun driftIsRepairedOnTheNextLocalEnforcementPass() {
        val platform = Platform()
        OwnerUserRestrictions.enforce(platform)
        platform.writes.clear()
        platform.restrictions.remove(UserManager.DISALLOW_USER_SWITCH)
        platform.logout = true
        assertTrue(OwnerUserRestrictions.enforce(platform).fullyEnforced)
        assertEquals(listOf(UserManager.DISALLOW_USER_SWITCH, "logout:false"), platform.writes)
    }

    @Test fun aDeniedSettingDoesNotPreventTheOtherRestrictionsOrALaterRetry() {
        val platform = Platform().apply { rejected = UserManager.DISALLOW_ADD_USER }
        val result = OwnerUserRestrictions.enforce(platform)
        assertFalse(result.fullyEnforced)
        assertEquals(listOf("${UserManager.DISALLOW_ADD_USER}: SecurityException"), result.errors)
        assertTrue(UserManager.DISALLOW_USER_SWITCH in platform.restrictions)
        assertFalse(platform.logout)
        platform.rejected = null
        assertTrue(OwnerUserRestrictions.enforce(platform).fullyEnforced)
    }

    @Test fun aSetterThatSilentlyDoesNothingIsNotReportedAsEnforced() {
        val platform = Platform().apply {
            ignoreRestriction = UserManager.DISALLOW_USER_SWITCH
            ignoreLogout = true
        }
        val result = OwnerUserRestrictions.enforce(platform)
        assertFalse(result.fullyEnforced)
        assertTrue(result.errors.any { it.startsWith(UserManager.DISALLOW_USER_SWITCH) })
        assertTrue(result.errors.any { it.startsWith("logout disabled") })
    }

    private fun source(feature: String) = listOf(
        File("src/main/java/com/fleet/dpc/feature/$feature.kt"),
        File("app/src/main/java/com/fleet/dpc/feature/$feature.kt"),
    ).first { it.isFile }.readText()

    @Test fun lifecycleWiringEnforcesAfterEnrollmentBeforeNetworkAndAfterCommands() {
        val worker = source("enrollment/EnrollmentWorker")
        val stored = worker.indexOf("DpcConfig.storeCredentials(context, server, mode, deviceId, secret)")
        val enforced = worker.indexOf("OwnerUserRestrictions.enforce(context)", stored)
        assertTrue(stored >= 0 && enforced > stored && enforced < worker.indexOf("HeartbeatScheduler.startReporting(context)", stored))
        val heartbeat = source("heartbeat/Heartbeat")
        assertTrue(heartbeat.indexOf("OwnerUserRestrictions.enforce(context)") >= 0)
        assertTrue(heartbeat.indexOf("OwnerUserRestrictions.enforce(context)") <
            heartbeat.indexOf("DpcApi.post(serverUrl, \"/api/v1/fleet/android_dpc/heartbeat\""))
        val receiver = source("heartbeat/Receivers").substringAfter("class BootReceiver")
        assertTrue(receiver.contains("Intent.ACTION_BOOT_COMPLETED") && receiver.contains("Intent.ACTION_MY_PACKAGE_REPLACED"))
        assertTrue(receiver.contains("OwnerUserRestrictions.enforce(context)"))
        val execute = source("commands/CommandExecutor").substringAfter("fun execute(context: Context, commands: JSONArray): JSONObject {")
            .substringBefore("private fun JSONObject.intOrNull")
        assertTrue(execute.contains("finally {"))
        assertTrue(execute.contains("OwnerUserRestrictions.enforce(context)"))
    }

    @Test fun androidAdapterAndEnrollmentGateKeepTheRequiredDpmContract() {
        val implementation = source("devicepolicy/OwnerUserRestrictions")
        assertTrue(implementation.contains("if (!DpcConfig.isEnrolled(context)) return"))
        assertTrue(implementation.contains("dpm.isDeviceOwnerApp(admin.packageName)"))
        assertTrue(implementation.contains("dpm.addUserRestriction(admin, key)"))
        assertTrue(implementation.contains("dpm.setLogoutEnabled(admin, false)"))
        assertFalse(implementation.contains("clearUserRestriction"))
        assertFalse(implementation.contains("removeUser("))
        assertFalse(implementation.contains("switchUser("))
    }
}
