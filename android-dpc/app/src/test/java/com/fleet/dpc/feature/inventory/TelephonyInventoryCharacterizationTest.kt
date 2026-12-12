package com.fleet.dpc.feature.inventory

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Source-pinned pre-extraction model. This is not a live TelephonyManager test. */
class TelephonyInventoryCharacterizationTest {
    private fun firstNonUnknown(vararg candidates: String?): String =
        candidates.firstOrNull { !it.isNullOrBlank() && it != "unknown" } ?: "unknown"

    private fun legacyModel(
        hasService: Boolean = true,
        sdk: Int = 34,
        imei: String? = "",
        meid: String? = "",
        carrier: String? = "",
        number: String? = "",
        iccid: String? = "",
        properties: Map<String, String> = emptyMap(),
    ): JSONObject {
        if (!hasService) return JSONObject()
        val id = (if (sdk >= 26) imei ?: "" else "").ifBlank {
            firstNonUnknown(properties["ril.gsm.imei"].orEmpty(), properties["persist.radio.imei"].orEmpty())
        }
        val cdma = if (sdk >= 26) meid ?: "" else ""
        val name = (carrier ?: "").ifBlank { properties["gsm.operator.alpha"].orEmpty() }
        val phone = number ?: ""
        val sim = if (sdk >= 28) iccid ?: "" else ""
        if (id.isBlank() && cdma.isBlank() && name.isBlank() && phone.isBlank() && sim.isBlank()) return JSONObject()
        return JSONObject().put("imei", id).put("phone_number", phone)
            .put("carrier_name", name).put("iccid", sim)
    }

    @Test fun normalValuesAndMeidOnlyKeepExactlyFourFields() {
        val value = legacyModel(imei = "123", carrier = "Mobile", number = "555", iccid = "SIM")
        assertEquals(setOf("imei", "phone_number", "carrier_name", "iccid"), value.keys().asSequence().toSet())
        assertEquals(listOf("123", "555", "Mobile", "SIM"), listOf("imei", "phone_number", "carrier_name", "iccid")
            .map(value::getString))
        val meidOnly = legacyModel(meid = "CDMA")
        assertEquals("unknown", meidOnly.getString("imei"))
        assertFalse(meidOnly.has("meid"))
        assertEquals(4, meidOnly.length())
    }

    @Test fun absentRadioNullFieldsAndUnknownOrMissingPropertiesKeepOriginalShape() {
        assertEquals(0, legacyModel(hasService = false).length())
        val missing = legacyModel(imei = null, meid = null, carrier = null, number = null, iccid = null)
        assertEquals("unknown", missing.getString("imei"))
        assertEquals(4, missing.length()) // "unknown" is nonblank: legacy includes empty sibling fields.
        val fallback = legacyModel(properties = mapOf("ril.gsm.imei" to "unknown",
            "persist.radio.imei" to "backup", "gsm.operator.alpha" to "Carrier"))
        assertEquals("backup", fallback.getString("imei"))
        assertEquals("Carrier", fallback.getString("carrier_name"))
    }

    @Test fun olderSdkGatesIdsButStillUsesPropertyFallbackAndJsonArrayCondition() {
        val beforeO = legacyModel(sdk = 25, imei = "not-read", meid = "not-read", iccid = "not-read")
        assertEquals("unknown", beforeO.getString("imei"))
        assertEquals("", beforeO.getString("iccid"))
        val beforeP = legacyModel(sdk = 27, imei = "IMEI", iccid = "not-read")
        assertEquals("", beforeP.getString("iccid"))
        val os = JSONObject().apply { if (beforeP.length() > 0) put("telephony_infos", JSONArray().put(beforeP)) }
        assertEquals(1, os.getJSONArray("telephony_infos").length())
        // A missing TelephonyManager is the normal path to an absent array.
        assertFalse(JSONObject().apply { val absent = legacyModel(hasService = false)
            if (absent.length() > 0) put("telephony_infos", JSONArray().put(absent)) }
            .has("telephony_infos"))
    }

    @Test fun sourcePinsAcquisitionOrderIndependentCatchesAndNoMeidKey() {
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt")).first { it.isFile }.readText()
        val body = listOf(File("src/main/java/com/fleet/dpc/feature/inventory/TelephonyInventoryCollector.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/inventory/TelephonyInventoryCollector.kt"))
            .first { it.isFile }.readText()
        var previous = -1
        for (marker in listOf("val imei = try {", "source.imei()", "could not read IMEI", "getSystemProperty(\"ril.gsm.imei\")",
            "getSystemProperty(\"persist.radio.imei\")", "source.meid()", "source.carrierName()",
            "getSystemProperty(\"gsm.operator.alpha\")", "source.phoneNumber()", "source.iccid()", "if (imei.isBlank() && meid.isBlank()",
            "put(\"imei\", imei)", "put(\"phone_number\", phoneNumber)", "put(\"carrier_name\", carrierName)",
            "put(\"iccid\", iccid)")) {
            val found = body.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > previous)
            previous = found
        }
        assertFalse(body.contains("put(\"meid\""))
        assertTrue(body.contains("context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager"))
        assertTrue(body.contains("if (tm == null) return JSONObject()"))
        assertTrue(body.contains("Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tm.imei"))
        assertTrue(body.contains("Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tm.meid"))
        assertTrue(body.contains("Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) tm.simSerialNumber"))
        assertTrue(src.contains("collectTelephonyInfo(context, ::getSystemProperty)"))
        assertTrue(src.contains("if (telephony.length() > 0) {\n                put(\"telephony_infos\", JSONArray().put(telephony))"))
    }
}
