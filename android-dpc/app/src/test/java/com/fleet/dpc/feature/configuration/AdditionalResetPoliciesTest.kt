package com.fleet.dpc.feature.configuration

import com.fleet.dpc.feature.devicepolicy.ProfileRestrictions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AdditionalResetPoliciesTest {
    private val fields = mapOf("networkResetDisabled" to "no_network_reset", "fleetDpcAppsControlDisabled" to "no_control_apps")

    @Test fun strictBooleanValidationForBothPolicies() {
        for (field in fields.keys) {
            for (value in listOf(true, false)) PolicySchema.validate(JSONObject().put(field, value), 24)
            for (bad in listOf(JSONObject.NULL, "false", 0, 1, JSONObject(), JSONArray())) {
                assertThrows(IllegalArgumentException::class.java) { PolicySchema.validate(JSONObject().put(field, bad), 34) }
            }
        }
    }

    @Test fun bothDirectionsMapExactRestrictionAndRepeatSafely() {
        for ((field, restriction) in fields) for (api in listOf(24, 34)) {
            val calls = mutableListOf<String>()
            for (value in listOf(true, true, false, false)) ProfileRestrictions.apply(field, value, api, true,
                { calls.add("add:$it") }, { calls.add("clear:$it") })
            assertEquals(listOf("add:$restriction", "add:$restriction", "clear:$restriction", "clear:$restriction"), calls)
        }
    }

    @Test fun profileOwnerCannotEnableOrClearAndDeniedPlatformCallsFail() {
        for (field in fields.keys) for (value in listOf(true, false)) {
            assertThrows(UnsupportedOperationException::class.java) {
                ProfileRestrictions.apply(field, value, 34, false, { fail() }, { fail() })
            }
            val result = ProfileApplicationResult("a".repeat(64))
            result.setting(field, "apply", value, {
                ProfileRestrictions.apply(field, value, 34, true,
                    { throw SecurityException("denied") }, { throw SecurityException("denied") })
            }, { fail(); null })
            assertFalse(result.verified)
            assertEquals("failed", result.json().getJSONArray("settings").getJSONObject(0).getString("status"))
        }
    }

    @Test fun ownEffectiveAndScalarEvidenceMustAllMatch() {
        for (field in fields.keys) for (expected in listOf(true, false)) {
            for (own in listOf(true, false)) for (effective in listOf(true, false)) {
                val result = ProfileApplicationResult("a".repeat(64))
                result.setting(field, "apply", expected, {}, {
                    check(ProfileRestrictions.matches(expected, own, effective)); effective
                })
                assertEquals(expected == own && expected == effective, result.verified)
            }
            val missing = ProfileApplicationResult("a".repeat(64))
            missing.setting(field, "apply", expected, {}, { null })
            assertFalse(missing.verified)
        }
    }

    @Test fun removalAndPartialAttemptsRetainFalseBaselinesWithoutTouchingOtherSettings() {
        val original = JSONObject().put("cameraDisabled", true)
        val next = JSONObject().put("factoryResetDisabled", true)
        fields.keys.forEach { next.put(it, true) }
        val tracked = PolicySchema.managedState(original, next)
        val baseline = PolicySchema.readBackState(tracked, original)
        assertTrue(baseline.getBoolean("cameraDisabled"))
        fields.keys.forEach { field ->
            assertFalse(baseline.getBoolean(field))
            assertFalse(PolicySchema.resetValues(PolicySchema.resetValues(tracked)).getBoolean(field))
        }
        assertEquals(fields.keys + "factoryResetDisabled", PolicySchema.removedKeys(tracked, original))
        PolicySchema.validate(baseline, 34)
    }

    @Test fun verifiedEvidencePreservesExplicitFalseAndRemovalOperation() {
        for (field in fields.keys) for (value in listOf(true, false)) {
            val result = ProfileApplicationResult("a".repeat(64))
            result.setting(field, if (value) "apply" else "remove", value, {}, { value })
            val evidence = result.requireVerified().getJSONArray("settings").getJSONObject(0)
            assertEquals(value, evidence.getBoolean("observed"))
            assertEquals(value, evidence.getBoolean("expected"))
        }
    }
}
