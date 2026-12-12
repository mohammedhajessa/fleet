package com.fleet.dpc.feature.configuration

import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.devicepolicy.PolicyVerification
import com.fleet.dpc.feature.devicepolicy.ProfileRestrictions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfileApplicationResultTest {
    @Test fun pendingReadBackRetainsBrowserRemovalBesideRemainingProfilesAndAcrossRetries() {
        val old=JSONObject("""{"cameraDisabled":true,"fleetDpcBrowserPolicy":{"managedBrowser":{"packageName":"com.brave.browser","incognitoDisabled":true}}}""")
        val next=JSONObject("""{"cameraDisabled":true}""")
        val state=PolicySchema.readBackState(old,next)
        assertTrue(state.getBoolean("cameraDisabled"))
        assertEquals(0,state.getJSONObject("fleetDpcBrowserPolicy").length())
        assertEquals(state.toString(),PolicySchema.readBackState(state,next).toString())
        val removed=PolicySchema.readBackState(state,null)
        assertFalse(removed.getBoolean("cameraDisabled"))
        assertEquals(0,removed.getJSONObject("fleetDpcBrowserPolicy").length())
        assertFalse(next.has("fleetDpcBrowserPolicy"))
    }
    private val fields = listOf("cameraDisabled", "bluetoothDisabled", "setWallpaperDisabled", "funDisabled")
    private val checksum = "a".repeat(64)

    @Test fun fourPoliciesValidateTrueAndFalseAndUseDistinctRestrictions() {
        for (value in listOf(true, false)) for (field in fields) {
            PolicySchema.validate(JSONObject().put(field, value), 26)
            assertThrows(IllegalArgumentException::class.java) {
                PolicySchema.validate(JSONObject().put(field, "true"), 34)
            }
        }
        assertEquals("no_bluetooth", ProfileRestrictions.key("bluetoothDisabled", 26, true))
        assertEquals("no_set_wallpaper", ProfileRestrictions.key("setWallpaperDisabled", 24, true))
        assertEquals("no_fun", ProfileRestrictions.key("funDisabled", 24, true))
        assertNull(ProfileRestrictions.key("bluetoothContactSharingDisabled", 34, true))
        assertNull(ProfileRestrictions.key("cameraDisabled", 34, true))
    }

    @Test fun bluetoothRequiresSupportedApiAndDeviceOwnerWithoutSubstitutingContactSharing() {
        assertThrows(UnsupportedOperationException::class.java) {
            PolicySchema.validate(JSONObject().put("bluetoothDisabled", true), 25)
        }
        assertThrows(UnsupportedOperationException::class.java) { ProfileRestrictions.key("bluetoothDisabled", 25, true) }
        assertThrows(UnsupportedOperationException::class.java) { ProfileRestrictions.key("bluetoothDisabled", 34, false) }
        PolicySchema.validate(JSONObject().put("bluetoothContactSharingDisabled", true), 24)
    }

    @Test fun eachPolicyRequiresReadbackNotJustASuccessfulSetter() {
        for (field in fields) {
            val report = ProfileApplicationResult(checksum)
            report.setting(field, "apply", true, {}, { error("$field read-back did not match") })
            assertFalse(report.verified)
            assertThrows(ProfileApplicationException::class.java) { report.requireVerified() }
            assertEquals("failed", report.json().getJSONArray("settings").getJSONObject(0).getString("status"))
        }
    }

    @Test fun readbackMustMatchBothOwnAndEffectivePolicyIncludingRemovalConflicts() {
        assertTrue(ProfileRestrictions.matches(true, true, true))
        assertTrue(ProfileRestrictions.matches(false, false, false))
        assertFalse(ProfileRestrictions.matches(true, true, false))
        assertFalse(ProfileRestrictions.matches(true, false, true))
        assertFalse(ProfileRestrictions.matches(false, false, true))
        for (field in fields) {
            val report = ProfileApplicationResult(checksum)
            report.setting(field, "apply", true, {}, { false })
            assertFalse(report.verified)
            assertThrows(ProfileApplicationException::class.java) { report.requireVerified() }
        }
        // Other supported Boolean settings verify through their existing DPM matcher,
        // without requiring the new scalar observation field.
        val other = ProfileApplicationResult(checksum)
        other.setting("screenCaptureDisabled", "apply", true, {}, { null })
        assertTrue(other.verified)
    }

    @Test fun successfulRepeatedApplicationAndRemovalHaveFreshPerSettingEvidence() {
        val state = mutableMapOf<String, Boolean>()
        for (value in listOf(true, true, false, false)) {
            val report = ProfileApplicationResult(checksum)
            for (field in fields) report.setting(field, if (value) "apply" else "remove", value,
                { state[field] = value }, { check(state[field] == value); state[field] })
            assertTrue(report.verified)
            val evidence = report.requireVerified()
            assertEquals(checksum, evidence.getString("checksum"))
            assertEquals(4, evidence.getJSONArray("settings").length())
            for (i in fields.indices) {
                val setting = evidence.getJSONArray("settings").getJSONObject(i)
                assertEquals(value, setting.getBoolean("observed"))
                assertEquals("verified", setting.getString("status"))
            }
        }
    }

    @Test fun mixedFailureReportsEverySettingAndDispatcherTransportsEvidenceOnError() {
        val command = JSONObject().put("command_uuid", "mixed").put("command_type", "apply_profile")
        val result = CommandDispatcher(applyProfile = {
            val report = ProfileApplicationResult(checksum)
            for (field in fields) report.setting(field, "apply", true, {
                when (field) {
                    "bluetoothDisabled" -> throw UnsupportedOperationException("requires Device Owner")
                    "setWallpaperDisabled" -> throw SecurityException("denied by platform")
                }
            }, { true })
            report.requireVerified()
        }) { _, _, _ -> }.execute(JSONArray().put(command)).getJSONArray("results").getJSONObject(0)
        assertEquals("error", result.getString("status"))
        assertNotEquals("policy_verified", result.getString("error_code"))
        val evidence = result.getJSONObject("policy_verification").getJSONArray("settings")
        assertEquals(listOf("verified", "unsupported", "failed", "verified"),
            (0 until evidence.length()).map { evidence.getJSONObject(it).getString("status") })
        assertTrue(result.getString("error_message").contains("bluetoothDisabled"))
        assertTrue(result.getString("error_message").contains("setWallpaperDisabled"))
    }

    @Test fun statusBarApplyAndRemovalDistinguishUnavailableReadBackMismatchAndSetterFailure() {
        for (disabled in listOf(true, false)) {
            val operation = if (disabled) "apply" else "remove"
            for ((outcome, accepted, observed) in listOf(
                Triple("unverified", true, null),
                Triple("verified", true, disabled),
                Triple("failed", true, !disabled),
                Triple("failed", false, null),
            )) {
                val command = JSONObject().put("command_uuid", "status-bar").put("command_type", "apply_profile")
                var setterCalled = false
                var readBackCalled = false
                val response = CommandDispatcher(applyProfile = {
                    val report = ProfileApplicationResult(checksum)
                    report.setting("statusBarDisabled", operation, disabled, apply = {
                        PolicyVerification.applyStatusBar { setterCalled = true; accepted }
                    }, readBack = { readBackCalled = true; observed })
                    assertFalse(report.awaitingVerification)
                    report.requireVerified()
                }) { _, _, _ -> }.execute(JSONArray().put(command)).getJSONArray("results").getJSONObject(0)
                assertTrue(setterCalled)
                assertEquals(accepted, readBackCalled)
                val evidence = response.getJSONObject("policy_verification").getJSONArray("settings").getJSONObject(0)
                assertEquals(outcome, evidence.getString("status"))
                assertEquals(operation, evidence.getString("operation"))
                assertEquals(disabled, evidence.getBoolean("expected"))
                if (outcome == "verified") {
                    assertEquals(disabled, evidence.getBoolean("observed"))
                    assertEquals("acknowledged", response.getString("status"))
                    assertEquals("policy_verified", response.getString("error_code"))
                } else {
                    assertFalse(evidence.has("observed"))
                    assertEquals("error", response.getString("status"))
                    assertEquals("ProfileApplicationException", response.getString("error_code"))
                    val message = response.getString("error_message")
                    val expected = when {
                        !accepted -> "Android rejected the status bar setting"
                        observed == null -> "Android accepted the status bar setting; independent verification is unavailable"
                        else -> "read-back did not match"
                    }
                    assertTrue(message, message.contains(expected))
                }
            }
        }
    }

    @Test fun attemptedSettingsSurvivePartialFailureSoRemovalCanUndoThem() {
        val before = JSONObject().put("cameraDisabled", true)
        val attempt = JSONObject().put("bluetoothDisabled", true).put("setWallpaperDisabled", true).put("funDisabled", true)
        val tracked = PolicySchema.managedState(before, attempt)
        assertEquals(fields.toSet(), PolicySchema.removedKeys(tracked, null))
        assertEquals(setOf("bluetoothDisabled", "setWallpaperDisabled", "funDisabled"), PolicySchema.removedKeys(tracked, before))
        val cleared = PolicySchema.resetValues(tracked)
        for (field in fields) assertFalse(cleared.getBoolean(field))
        PolicySchema.validate(cleared, 34)
        // A retry after the empty-policy result POST was lost still has false baselines to read.
        val again = PolicySchema.resetValues(cleared)
        for (field in fields) assertFalse(again.getBoolean(field))
    }
}
