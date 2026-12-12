package com.fleet.dpc.feature.configuration

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PolicySchemaTest {
    @Test fun validatesSupportedDeviceOwnerPolicyAndRemoval() {
        val before = JSONObject("""{"cameraDisabled":true,"passwordRequirements":{"passwordQuality":"PASSWORD_QUALITY_NUMERIC","passwordMinimumLength":6},"fleetDpcApplications":[{"packageName":"com.example.app","hidden":true}],"fleetDpcKiosk":{"mode":"allowlist","packageName":"com.example.app"}}""")
        PolicySchema.validate(before)
        val after = JSONObject("""{"cameraDisabled":false,"fleetDpcKiosk":{"mode":"none"}}""")
        PolicySchema.validate(after)
        assertEquals(setOf("passwordRequirements", "fleetDpcApplications"), PolicySchema.removedKeys(before, after))
        val edit = JSONObject("""{"fleetDpcApplications":[]}""")
        assertEquals("com.example.app", PolicySchema.removedApplications(before, edit).getJSONObject(0).getString("packageName"))
    }

    @Test fun invalidAndUnsupportedSettingsAreRefusedBeforeAnyDpmCall() {
        listOf("""{"cameraDisabled":"true"}""", """{"passwordRequirements":{"unmappedField":2}}""",
            """{"passwordRequirements":{"passwordQuality":"UNKNOWN"}}""",
            """{"fleetDpcApplications":[{"packageName":"com.example.app","hidden":true},{"packageName":"com.example.app","hidden":false}]}""",
            """{"fleetDpcKiosk":{"mode":"blocklist","packageName":"com.example.app"}}""",
            """{"passwordPolicies":[]}""", """{"statusReportingSettings":{}}""").forEach { json ->
            assertThrows(RuntimeException::class.java) { PolicySchema.validate(JSONObject(json)) }
        }
    }

    @Test fun usbFileTransferRestrictionDoesNotRequireTheApi31PortSwitch() {
        val policy = JSONObject("""{"usbFileTransferDisabled":true,"statusBarDisabled":true,"autoTimeRequired":false,"passwordExpirationTimeout":3600000}""")
        PolicySchema.validate(policy, 24)
        PolicySchema.validate(policy, 30)
        PolicySchema.validate(policy, 31)
    }

    @Test fun debuggingAndUsbDataSignalingPoliciesValidateTypesAndApiGates() {
        PolicySchema.validate(JSONObject("""{"fleetDpcDebuggingDisabled":true,"usbDataSignalingDisabled":true}"""), 31)
        PolicySchema.validate(JSONObject("""{"fleetDpcDebuggingDisabled":false}"""), 24)
        assertThrows(UnsupportedOperationException::class.java) {
            PolicySchema.validate(JSONObject("""{"usbDataSignalingDisabled":true}"""), 30)
        }
        for (json in listOf(
            """{"fleetDpcDebuggingDisabled":"true"}""",
            """{"usbDataSignalingDisabled":"true"}""",
            """{"fleetDpcDebuggingDisabled":1}""",
            """{"usbDataSignalingDisabled":1}""",
        )) {
            assertThrows(RuntimeException::class.java) { PolicySchema.validate(JSONObject(json)) }
        }
    }

    @Test fun singleDeviceScopedPasswordPolicyKeepsExistingPasswordLifecycle() {
        PolicySchema.validate(JSONObject("""{"passwordPolicies":[{"passwordScope":"SCOPE_DEVICE","passwordQuality":"COMPLEXITY_MEDIUM","minimumPasswordLength":8,"maximumPasswordsForWipe":10}]}"""), 24)
        assertThrows(RuntimeException::class.java) {
            PolicySchema.validate(JSONObject("""{"passwordPolicies":[{"passwordScope":"SCOPE_PROFILE"}]}"""))
        }
        assertThrows(RuntimeException::class.java) {
            PolicySchema.validate(JSONObject("""{"passwordPolicies":[{"passwordQuality":"COMPLEXITY_LOW"}],"passwordRequirements":{}}"""))
        }
    }


    @Test fun maximumTimeToLockAcceptsServerStringAndNumericValues() {
        assertEquals(120000L, PolicySchema.parseMaximumTimeToLock("120000"))
        assertEquals(120000L, PolicySchema.parseMaximumTimeToLock(120000))
        assertEquals(0L, PolicySchema.parseMaximumTimeToLock("0"))
        assertEquals(0L, PolicySchema.parseMaximumTimeToLock(0))
        assertEquals(Long.MAX_VALUE, PolicySchema.parseMaximumTimeToLock(Long.MAX_VALUE.toString()))

        val stringProfile = JSONObject("""{"maximumTimeToLock":"120000","cameraDisabled":true}""")
        PolicySchema.validate(stringProfile)
        assertEquals(120000L, stringProfile.getLong("maximumTimeToLock"))

        val numericProfile = JSONObject("""{"maximumTimeToLock":120000}""")
        PolicySchema.validate(numericProfile)
        assertEquals(120000L, numericProfile.getLong("maximumTimeToLock"))
    }

    @Test fun maximumTimeToLockRejectsInvalidOrUnsafeValues() {
        for (value in listOf("abc", "", "-1", -1, "12.5", 12.5, true)) {
            assertThrows(IllegalArgumentException::class.java) {
                PolicySchema.parseMaximumTimeToLock(value)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            PolicySchema.parseMaximumTimeToLock(null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PolicySchema.parseMaximumTimeToLock(JSONObject())
        }
        assertThrows(IllegalArgumentException::class.java) {
            PolicySchema.parseMaximumTimeToLock(JSONArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            PolicySchema.parseMaximumTimeToLock("9223372036854775808")
        }
        for (json in listOf(
            """{"maximumTimeToLock":"abc"}""",
            """{"maximumTimeToLock":""}""",
            """{"maximumTimeToLock":"-1"}""",
            """{"maximumTimeToLock":-1}""",
            """{"maximumTimeToLock":"12.5"}""",
            """{"maximumTimeToLock":12.5}""",
            """{"maximumTimeToLock":true}""",
            """{"maximumTimeToLock":{}}""",
            """{"maximumTimeToLock":[]}""",
        )) {
            assertThrows(RuntimeException::class.java) { PolicySchema.validate(JSONObject(json)) }
        }
    }
}
