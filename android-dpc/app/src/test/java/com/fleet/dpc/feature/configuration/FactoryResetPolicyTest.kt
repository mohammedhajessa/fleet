package com.fleet.dpc.feature.configuration

import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.devicepolicy.ProfileRestrictions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FactoryResetPolicyTest {
    private val field = "factoryResetDisabled"
    private val checksum = "c".repeat(64)

    @Test fun strictBooleansOnlyWithoutChangingInputOrOtherPolicies() {
        for (value in listOf(true, false)) {
            val policy = JSONObject().put(field, value).put("cameraDisabled", true)
            val before = policy.toString()
            PolicySchema.validate(policy, 24)
            assertEquals(before, policy.toString())
            assertEquals(value, PolicySchema.normalize(policy)!!.getBoolean(field))
        }
        for (value in listOf(JSONObject.NULL, "true", "false", 0, 1, JSONObject(), JSONArray())) {
            assertThrows(IllegalArgumentException::class.java) {
                PolicySchema.validate(JSONObject().put(field, value), 34)
            }
        }
    }

    @Test fun addAndClearUseExactRestrictionAndRemainSafeToRepeat() {
        for (api in listOf(24, 26, 34)) {
            val calls = mutableListOf<String>()
            for (disabled in listOf(true, true, false, false)) {
                ProfileRestrictions.apply(field, disabled, api, true,
                    { calls.add("add:$it") }, { calls.add("clear:$it") })
            }
            assertEquals(listOf("add:no_factory_reset", "add:no_factory_reset",
                "clear:no_factory_reset", "clear:no_factory_reset"), calls)
        }
    }

    @Test fun bothDirectionsRequireDeviceOwnerBeforeCallingPlatform() {
        for (disabled in listOf(true, false)) {
            var called = false
            assertThrows(UnsupportedOperationException::class.java) {
                ProfileRestrictions.apply(field, disabled, 34, false,
                    { called = true }, { called = true })
            }
            assertFalse(called)
        }
    }

    @Test fun callbackSeamPreservesOtherMappedRestrictions() {
        for ((setting, restriction) in mapOf("bluetoothDisabled" to "no_bluetooth",
            "setWallpaperDisabled" to "no_set_wallpaper", "funDisabled" to "no_fun",
            "fleetDpcDebuggingDisabled" to "no_debugging_features")) {
            val calls = mutableListOf<String>()
            ProfileRestrictions.apply(setting, true, 34, true, { calls.add("add:$it") }, { fail() })
            ProfileRestrictions.apply(setting, false, 34, true, { fail() }, { calls.add("clear:$it") })
            assertEquals(listOf("add:$restriction", "clear:$restriction"), calls)
        }
    }

    @Test fun ownAndEffectiveRestrictionMustBothMatchIncludingExternalAuthorityConflict() {
        for (expected in listOf(true, false)) for (own in listOf(true, false)) for (effective in listOf(true, false)) {
            val report = ProfileApplicationResult(checksum)
            report.setting(field, "apply", expected, {}, {
                check(ProfileRestrictions.matches(expected, own, effective)) { "restriction conflict" }
                effective
            })
            assertEquals(expected == own && expected == effective, report.verified)
        }
        for (observation in listOf(null, "false", true)) {
            val report = ProfileApplicationResult(checksum)
            report.setting(field, "apply", false, {}, { observation })
            assertFalse(report.verified)
        }
    }

    @Test fun deniedSettersAndOwnerErrorsReachExistingResultsTransportWithoutReadback() {
        for (disabled in listOf(true, false)) for (owner in listOf(true, false)) {
            var read = false
            val command = JSONObject().put("command_uuid", "factory-reset-policy").put("command_type", "apply_profile")
            val result = CommandDispatcher(applyProfile = {
                val report = ProfileApplicationResult(checksum)
                report.setting(field, "apply", disabled, {
                    ProfileRestrictions.apply(field, disabled, 34, owner,
                        { throw SecurityException("denied") }, { throw SecurityException("denied") })
                }, { read = true; disabled })
                report.requireVerified()
            }) { _, _, _ -> }.execute(JSONArray().put(command)).getJSONArray("results").getJSONObject(0)
            assertFalse(read)
            assertEquals("error", result.getString("status"))
            assertNotEquals("policy_verified", result.getString("error_code"))
            val setting = result.getJSONObject("policy_verification").getJSONArray("settings").getJSONObject(0)
            assertEquals(if (owner) "failed" else "unsupported", setting.getString("status"))
            assertTrue(setting.getString("detail").contains(field))
        }
    }

    @Test fun omissionAndWholeProfileRemovalClearTrackedAttemptsAndRetainRetryEvidence() {
        val prior = JSONObject().put("cameraDisabled", true)
        val attempted = PolicySchema.managedState(prior, JSONObject().put(field, true))
        assertEquals(setOf(field), PolicySchema.removedKeys(attempted, prior))
        for (next in listOf(prior, null)) {
            val readBack = PolicySchema.readBackState(attempted, next)
            assertFalse(readBack.getBoolean(field))
            val cleared = PolicySchema.resetValues(attempted)
            PolicySchema.validate(cleared, 34)
            assertFalse(cleared.getBoolean(field))
            assertFalse(PolicySchema.resetValues(cleared).getBoolean(field))
            val report = ProfileApplicationResult(checksum)
            val calls = mutableListOf<String>()
            report.setting(field, "remove", cleared.getBoolean(field), {
                ProfileRestrictions.apply(field, cleared.getBoolean(field), 34, true,
                    { fail() }, { calls.add(it) })
            }, { false })
            assertEquals(listOf("no_factory_reset"), calls)
            assertTrue(report.verified)
            assertFalse(report.requireVerified().getJSONArray("settings").getJSONObject(0).getBoolean("observed"))
        }
        assertFalse(prior.has(field))
    }

    @Test fun successfulTrueFalseAndRetriesTransportFreshBooleanEvidence() {
        for (disabled in listOf(true, true, false, false)) {
            val result = CommandDispatcher(applyProfile = {
                val report = ProfileApplicationResult(checksum)
                report.setting(field, "apply", disabled, {}, { disabled })
                report.requireVerified()
            }) { _, _, _ -> }.execute(JSONArray().put(JSONObject().put("command_uuid", "policy")
                .put("command_type", "apply_profile"))).getJSONArray("results").getJSONObject(0)
            assertEquals("policy_verified", result.getString("error_code"))
            val evidence = result.getJSONObject("policy_verification")
            assertEquals(checksum, evidence.getString("checksum"))
            val setting = evidence.getJSONArray("settings").getJSONObject(0)
            assertEquals(disabled, setting.getBoolean("expected"))
            assertEquals(disabled, setting.getBoolean("observed"))
        }
    }
}
