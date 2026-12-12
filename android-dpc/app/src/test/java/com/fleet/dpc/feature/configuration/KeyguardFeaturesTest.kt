package com.fleet.dpc.feature.configuration

import android.app.admin.DevicePolicyManager as Dpm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class KeyguardFeaturesTest {
    @Test fun zeroAndAllSupportedBitCombinationsAreExactWithoutCoercion() {
        for (mask in 0..1023) {
            assertEquals(mask,KeyguardFeatures.parse(mask))
            assertEquals(mask,KeyguardFeatures.parse(mask.toLong()))
            PolicySchema.validate(JSONObject().put("keyguardDisabledFeatures",mask))
        }
        assertEquals(Int.MAX_VALUE,KeyguardFeatures.parse(Int.MAX_VALUE))
        assertEquals(Dpm.KEYGUARD_DISABLE_FEATURES_NONE,KeyguardFeatures.parse(JSONArray()))
    }

    @Test fun enumNamesMatchThePublicDPMConstantsNotEnumOrdinals() {
        val flags=mapOf(
            "KEYGUARD_DISABLED_FEATURE_UNSPECIFIED" to Dpm.KEYGUARD_DISABLE_FEATURES_NONE,
            "CAMERA" to Dpm.KEYGUARD_DISABLE_SECURE_CAMERA,
            "NOTIFICATIONS" to Dpm.KEYGUARD_DISABLE_SECURE_NOTIFICATIONS,
            "UNREDACTED_NOTIFICATIONS" to Dpm.KEYGUARD_DISABLE_UNREDACTED_NOTIFICATIONS,
            "TRUST_AGENTS" to Dpm.KEYGUARD_DISABLE_TRUST_AGENTS,
            "DISABLE_FINGERPRINT" to Dpm.KEYGUARD_DISABLE_FINGERPRINT,
            "DISABLE_REMOTE_INPUT" to Dpm.KEYGUARD_DISABLE_REMOTE_INPUT,
            "FACE" to Dpm.KEYGUARD_DISABLE_FACE, "IRIS" to Dpm.KEYGUARD_DISABLE_IRIS,
            "BIOMETRICS" to Dpm.KEYGUARD_DISABLE_BIOMETRICS,
            "SHORTCUTS" to Dpm.KEYGUARD_DISABLE_SHORTCUTS_ALL,
            "ALL_FEATURES" to Dpm.KEYGUARD_DISABLE_FEATURES_ALL,
        )
        for ((name,mask) in flags) assertEquals(mask,KeyguardFeatures.parse(JSONArray().put(name)))
        assertEquals(416,KeyguardFeatures.parse(JSONArray("""["FACE","BIOMETRICS"]""")))
        assertEquals(2,KeyguardFeatures.parse(JSONArray("""["CAMERA","CAMERA"]""")))
        assertEquals(34,KeyguardFeatures.parse(JSONArray("""["CAMERA","DISABLE_FINGERPRINT"]""")))
    }

    @Test fun malformedAndOutOfRangeValuesFailBeforeDPMCanReceiveThem() {
        for (raw in listOf("-1","-2147483648","1024","2048","2147483646","2147483648","4294967295",
            "9223372036854775807","9223372036854775808","9007199254740993","0.5","2.1","0.0","2e0",
            "\"0\"","\"CAMERA\"","true","false","null","{}","[0]","[null]","[true]","[[]]",
            "[\"UNKNOWN\"]","[\"KEYGUARD_DISABLE_FACE\"]","[\"face\"]","[\"WIDGETS_ALL\"]","[\"FACE\",1]")) {
            val p=JSONObject("""{"keyguardDisabledFeatures":$raw}""")
            assertThrows("invalid keyguard value: $raw",IllegalArgumentException::class.java) { PolicySchema.validate(p) }
        }
    }

    @Test fun normalizationAndRemovalPreserveMeaningAndDoNotMutateIncomingChecksumPayload() {
        for (raw in listOf("0","34","416","2147483647","[]","[\"FACE\",\"BIOMETRICS\"]")) {
            val input=JSONObject("""{"keyguardDisabledFeatures":$raw,"cameraDisabled":true}""")
            val before=input.toString()
            PolicySchema.validate(input)
            val normalized=PolicySchema.normalize(input)!!
            assertEquals(KeyguardFeatures.parse(input.get("keyguardDisabledFeatures")),KeyguardFeatures.parse(normalized.get("keyguardDisabledFeatures")))
            assertEquals(before,input.toString())
            val reset=PolicySchema.resetValues(normalized)
            PolicySchema.validate(reset)
            assertEquals(0,KeyguardFeatures.parse(reset.get("keyguardDisabledFeatures")))
        }
    }

    @Test fun legacyUnknownAttemptedBitsRemainRemovableWithoutAcceptingThemAsNewPolicy() {
        val legacy=JSONObject("""{"keyguardDisabledFeatures":1024}""")
        val stored=PolicySchema.normalize(legacy)!!
        assertThrows(IllegalArgumentException::class.java) { PolicySchema.validate(stored) }
        val reset=PolicySchema.resetValues(stored)
        PolicySchema.validate(reset)
        assertEquals(0,KeyguardFeatures.parse(reset.get("keyguardDisabledFeatures")))
    }
}
