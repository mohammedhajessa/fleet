package com.fleet.dpc.feature.configuration

import android.app.admin.DevicePolicyManager as Dpm
import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.devicepolicy.ProfilePasswordPlatform
import com.fleet.dpc.feature.devicepolicy.ProfilePasswordRequirements as Requirements
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfilePasswordRequirementsTest {
    /** Models Android R+ ordering checks AND inactive-field defaults, not lenient setters. */
    private class Platform(var currentQuality: Int = Dpm.PASSWORD_QUALITY_UNSPECIFIED) : ProfilePasswordPlatform {
        val defaults = mapOf(
            "passwordMinimumLength" to 0,
            "passwordMinimumLetters" to 1,
            "passwordMinimumUpperCase" to 0,
            "passwordMinimumLowerCase" to 0,
            "passwordMinimumNumeric" to 1,
            "passwordMinimumSymbols" to 1,
            "passwordMinimumNonLetter" to 0,
            "passwordHistoryLength" to 0,
        )
        val values = defaults.toMutableMap()
        val calls = mutableListOf<String>()
        var refuseQuality = false
        var ignoreQuality = false
        var ignoreMinimum = false
        var refuseMinimum = false
        var refuseRead = false
        fun threshold(field: String) = when (field) {
            "passwordMinimumLength" -> Dpm.PASSWORD_QUALITY_NUMERIC
            "passwordHistoryLength" -> Dpm.PASSWORD_QUALITY_UNSPECIFIED
            else -> Dpm.PASSWORD_QUALITY_COMPLEX
        }
        override fun quality(): Int {
            check(!refuseRead) { "quality getter unavailable" }
            return currentQuality
        }
        override fun setQuality(value: Int) {
            calls += "quality:$value"
            if (refuseQuality) throw SecurityException("quality denied")
            if (ignoreQuality || currentQuality == value) return
            currentQuality = value
            for (field in defaults.keys) if (value < threshold(field)) values[field] = defaults.getValue(field)
        }
        override fun read(field: String): Int {
            check(!refuseRead) { "minimum getter unavailable" }
            return values.getValue(field)
        }
        override fun write(field: String, value: Int) {
            check(currentQuality >= threshold(field)) {
                "password quality should be at least ${threshold(field)} for $field"
            }
            calls += "$field:$value"
            if (refuseMinimum) throw SecurityException("minimum denied")
            if (!ignoreMinimum) values[field] = value
        }
    }

    private fun json(raw: String) = JSONObject(raw)
    private fun numericRemoval(): JSONObject = PolicySchema.resetValues(json("""{
        "passwordRequirements":{"passwordQuality":"PASSWORD_QUALITY_NUMERIC","passwordMinimumLength":6}
    }""")).getJSONObject("passwordRequirements")

    @Test fun build127FailureIsReproducedAndAlreadyUnspecifiedCleanupDoesNotRepeatIllegalZeroSetter() {
        val p = Platform()
        assertThrows(IllegalStateException::class.java) { p.write("passwordMinimumLength", 0) }
        val removal = numericRemoval()
        Requirements.apply(removal, p)
        assertTrue(Requirements.matches(removal, p))
        assertEquals(listOf("quality:0"), p.calls)
    }

    @Test fun numericRemovalAndRestartedRetriesAreIdempotentWithoutTemporaryQualityElevation() {
        val p = Platform(Dpm.PASSWORD_QUALITY_NUMERIC)
        p.values["passwordMinimumLength"] = 6
        val removal = numericRemoval()
        repeat(4) {
            Requirements.apply(removal, p)
            assertEquals(Dpm.PASSWORD_QUALITY_UNSPECIFIED, p.currentQuality)
            assertTrue(Requirements.matches(removal, p))
        }
        assertEquals(0, p.values.getValue("passwordMinimumLength"))
        assertTrue(p.calls.all { it == "quality:0" })
    }

    @Test fun complexRemovalVerifiesInactiveDefaultsOfOneRatherThanImpossibleRawZeros() {
        val p = Platform(Dpm.PASSWORD_QUALITY_COMPLEX)
        for (field in p.values.keys) p.values[field] = 3
        val old = JSONObject().put("passwordQuality", "PASSWORD_QUALITY_COMPLEX")
        for (field in p.values.keys) old.put(field, 3)
        val removal = PolicySchema.resetValues(JSONObject().put("passwordRequirements", old)).getJSONObject("passwordRequirements")
        Requirements.apply(removal, p)
        assertTrue(Requirements.matches(removal, p))
        assertEquals(1, p.values.getValue("passwordMinimumLetters"))
        assertEquals(1, p.values.getValue("passwordMinimumNumeric"))
        assertEquals(1, p.values.getValue("passwordMinimumSymbols"))
        assertEquals(0, p.values.getValue("passwordHistoryLength"))
        assertEquals(listOf("quality:0", "passwordHistoryLength:0"), p.calls)
    }

    @Test fun numericApplicationRaisesRequestedQualityBeforeApplyingActiveLength() {
        val p = Platform()
        val req = json("""{"passwordQuality":"PASSWORD_QUALITY_NUMERIC","passwordMinimumLength":6}""")
        Requirements.apply(req, p)
        assertEquals(listOf("quality:131072", "passwordMinimumLength:6"), p.calls)
        assertTrue(Requirements.matches(req, p))
    }

    @Test fun complexApplicationStillEnforcesEveryRequestedPositiveMinimum() {
        val p = Platform()
        val req = json("""{"passwordQuality":"PASSWORD_QUALITY_COMPLEX","passwordMinimumLength":12,
            "passwordMinimumLetters":2,"passwordMinimumUpperCase":1,"passwordMinimumLowerCase":1,
            "passwordMinimumNumeric":2,"passwordMinimumSymbols":1,"passwordMinimumNonLetter":2,"passwordHistoryLength":4}""")
        Requirements.apply(req, p)
        assertEquals("quality:${Dpm.PASSWORD_QUALITY_COMPLEX}", p.calls.first())
        assertEquals(9, p.calls.size)
        assertTrue(Requirements.matches(req, p))
        p.values["passwordMinimumNumeric"] = 0
        assertFalse(Requirements.matches(req, p))
    }

    @Test fun downgradeFromComplexToNumericDoesNotInvokeInactiveClassSetters() {
        val p = Platform(Dpm.PASSWORD_QUALITY_COMPLEX)
        val req = json("""{"passwordQuality":"PASSWORD_QUALITY_NUMERIC","passwordMinimumLength":8,
            "passwordMinimumLetters":0,"passwordMinimumUpperCase":0,"passwordMinimumLowerCase":0,
            "passwordMinimumNumeric":0,"passwordMinimumSymbols":0,"passwordMinimumNonLetter":0}""")
        Requirements.apply(req, p)
        assertEquals(listOf("quality:131072", "passwordMinimumLength:8"), p.calls)
        assertTrue(Requirements.matches(req, p))
    }

    @Test fun positiveInapplicableRequirementsFailPreflightInsteadOfBeingDroppedOrChangingQuality() {
        for (raw in listOf(
            """{"passwordQuality":"PASSWORD_QUALITY_UNSPECIFIED","passwordMinimumLength":6}""",
            """{"passwordQuality":"PASSWORD_QUALITY_SOMETHING","passwordMinimumLength":6}""",
            """{"passwordQuality":"PASSWORD_QUALITY_NUMERIC","passwordMinimumLetters":1}""",
            """{"passwordQuality":"PASSWORD_QUALITY_ALPHANUMERIC","passwordMinimumSymbols":1}"""
        )) {
            val p = Platform(Dpm.PASSWORD_QUALITY_COMPLEX)
            assertThrows(IllegalArgumentException::class.java) { Requirements.apply(json(raw), p) }
            assertTrue(p.calls.isEmpty())
            assertEquals(Dpm.PASSWORD_QUALITY_COMPLEX, p.currentQuality)
        }
    }

    @Test fun omittedQualityAndOtherFieldsArePreservedForPartialUpdates() {
        val p = Platform(Dpm.PASSWORD_QUALITY_COMPLEX)
        p.values["passwordMinimumSymbols"] = 5
        val req = json("""{"passwordMinimumLength":10}""")
        Requirements.apply(req, p)
        assertEquals(listOf("passwordMinimumLength:10"), p.calls)
        assertEquals(5, p.values.getValue("passwordMinimumSymbols"))
        assertEquals(Dpm.PASSWORD_QUALITY_COMPLEX, p.currentQuality)
        assertTrue(Requirements.matches(req, p))
    }

    @Test fun zeroWithoutQualityIsSafeForThePasswordPoliciesComplexityNoneRemovalAlias() {
        for (quality in listOf(Dpm.PASSWORD_QUALITY_UNSPECIFIED, Dpm.PASSWORD_QUALITY_SOMETHING)) {
            val p = Platform(quality)
            val req = json("""{"passwordMinimumLength":0}""")
            Requirements.apply(req, p)
            assertTrue(p.calls.isEmpty())
            assertTrue(Requirements.matches(req, p))
            assertFalse(Requirements.matches(json("""{"passwordMinimumLength":6}"""), p))
        }
    }

    @Test fun passwordHistoryMustActuallyClearEvenWhenQualityIsUnspecified() {
        val p = Platform()
        p.values["passwordHistoryLength"] = 5
        val req = json("""{"passwordHistoryLength":0}""")
        assertFalse(Requirements.matches(req, p))
        Requirements.apply(req, p)
        assertEquals(listOf("passwordHistoryLength:0"), p.calls)
        assertTrue(Requirements.matches(req, p))
        p.values["passwordHistoryLength"] = 5
        p.ignoreMinimum = true
        Requirements.apply(req, p)
        assertFalse(Requirements.matches(req, p))
    }

    @Test fun qualityRefusalOrMismatchIsNotAcceptedAsSuccessfulCleanup() {
        val p = Platform(Dpm.PASSWORD_QUALITY_NUMERIC)
        p.refuseQuality = true
        assertThrows(SecurityException::class.java) { Requirements.apply(numericRemoval(), p) }
        p.refuseQuality = false
        p.ignoreQuality = true
        assertThrows(IllegalStateException::class.java) { Requirements.apply(numericRemoval(), p) }
        assertFalse(Requirements.matches(numericRemoval(), p))
    }

    @Test fun activeSetterDenialsAndReadBackFailuresStillFail() {
        val p = Platform(Dpm.PASSWORD_QUALITY_NUMERIC)
        val req = json("""{"passwordMinimumLength":8}""")
        p.refuseMinimum = true
        assertThrows(SecurityException::class.java) { Requirements.apply(req, p) }
        p.refuseMinimum = false
        p.ignoreMinimum = true
        Requirements.apply(req, p)
        assertFalse(Requirements.matches(req, p))
        p.refuseRead = true
        assertThrows(IllegalStateException::class.java) { Requirements.matches(req, p) }
    }

    @Test fun malformedOrUnknownInputsNeverMutatePolicy() {
        for (raw in listOf(
            """{"passwordQuality":"unknown"}""", """{"passwordQuality":null}""",
            """{"passwordMinimumLength":-1}""", """{"passwordMinimumLength":1001}""",
            """{"passwordMinimumLength":"0"}""", """{"passwordMinimumLength":1.5}""",
            """{"passwordMinimumLength":null}""", """{"unknownField":0}"""
        )) {
            val p = Platform()
            assertThrows(IllegalArgumentException::class.java) { Requirements.apply(json(raw), p) }
            assertTrue(p.calls.isEmpty())
        }
    }

    @Test fun removingOldPasswordBesideNewBrowserProfileLeavesOnlyBrowserVerificationPending() {
        val p = Platform() // The earlier failed command already lowered quality.
        val old = json("""{"passwordRequirements":{"passwordQuality":"PASSWORD_QUALITY_NUMERIC","passwordMinimumLength":6}}""")
        val next = json("""{"cameraDisabled":true,"fleetDpcBrowserPolicy":{"managedBrowser":{"packageName":"com.brave.browser","incognitoDisabled":true}}}""")
        val removal = PolicySchema.resetValues(old).getJSONObject("passwordRequirements")
        assertTrue("passwordRequirements" in PolicySchema.removedKeys(old, next))
        val result = CommandDispatcher(applyProfile = {
            val report = ProfileApplicationResult("a".repeat(64))
            report.setting("passwordRequirements", "remove", removal,
                { Requirements.apply(removal, p) }, { check(Requirements.matches(removal, p)); null })
            report.setting("cameraDisabled", "apply", true, {}, { true })
            report.setting("fleetDpcBrowserPolicy", "apply", next.getJSONObject("fleetDpcBrowserPolicy"), {}, {
                json("""{"scope":"android_dpm","controls":[],"browser":{"enforcement":"unverified"}}""")
            })
            report.requireVerified()
        }) { _, _, _ -> }.execute(JSONArray().put(json("""{"command_uuid":"retry","command_type":"apply_profile"}""")))
            .getJSONArray("results").getJSONObject(0)
        assertEquals("acknowledged", result.getString("status"))
        assertEquals("policy_verification_pending", result.getString("error_code"))
        val settings = result.getJSONObject("policy_verification").getJSONArray("settings")
        assertEquals("verified", settings.getJSONObject(0).getString("status"))
        assertEquals("unverified", settings.getJSONObject(2).getString("status"))
        assertFalse(result.getString("error_message").contains("password quality should"))
    }

    @Test fun incompleteRemovalRemainsFailedRatherThanAcknowledgedOrHidden() {
        for (failure in listOf("quality", "history")) {
            val p = Platform(Dpm.PASSWORD_QUALITY_NUMERIC)
            p.values["passwordHistoryLength"] = 5
            p.ignoreQuality = failure == "quality"
            p.ignoreMinimum = failure == "history"
            val removal = numericRemoval().put("passwordHistoryLength", 0)
            val result = CommandDispatcher(applyProfile = {
                val report = ProfileApplicationResult("b".repeat(64))
                report.setting("passwordRequirements", "remove", removal,
                    { Requirements.apply(removal, p) }, { check(Requirements.matches(removal, p)) { "read-back mismatch" }; null })
                report.requireVerified()
            }) { _, _, _ -> }.execute(JSONArray().put(json("""{"command_uuid":"removal","command_type":"apply_profile"}""")))
                .getJSONArray("results").getJSONObject(0)
            assertEquals("error", result.getString("status"))
            assertEquals("ProfileApplicationException", result.getString("error_code"))
            assertEquals("failed", result.getJSONObject("policy_verification").getJSONArray("settings").getJSONObject(0).getString("status"))
        }
    }
}
