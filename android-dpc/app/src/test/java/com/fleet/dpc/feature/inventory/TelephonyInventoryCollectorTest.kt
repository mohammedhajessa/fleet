package com.fleet.dpc.feature.inventory

import org.junit.Assert.*
import org.junit.Test

/** Fake radio only: the framework version gates and real-device permissions need Android validation. */
class TelephonyInventoryCollectorTest {
    private class Radio : TelephonyInventorySource {
        val calls = mutableListOf<String>()
        var id: String? = null
        var cdma: String? = null
        var carrier: String? = null
        var phone: String? = null
        var sim: String? = null
        var fail: String? = null
        var failure: Exception = SecurityException("permission denied")
        private fun read(key: String, value: String?): String? {
            calls += key
            if (key == fail) throw failure
            return value
        }
        override fun imei() = read("imei", id)
        override fun meid() = read("meid", cdma)
        override fun carrierName() = read("carrier", carrier)
        override fun phoneNumber() = read("phone", phone)
        override fun iccid() = read("iccid", sim)
    }

    private fun collect(
        radio: Radio,
        props: Map<String, String> = emptyMap(),
        propertiesRead: MutableList<String>? = null,
        warnings: MutableList<Exception>? = null,
    ) =
        TelephonyInventoryCollector(radio, { key -> propertiesRead?.add(key); props[key] ?: "" },
            { first, second -> listOf(first, second).firstOrNull { it.isNotBlank() && it != "unknown" } ?: "unknown" },
            warn = { _, error -> warnings?.add(error) })
            .collect()

    @Test fun normalValuesAndQueryOrderKeepExactJson() {
        val radio = Radio().apply { id = "id"; cdma = "not serialized"; carrier = "carrier"; phone = "phone"; sim = "sim" }
        val props = mutableListOf<String>()
        val json = collect(radio, propertiesRead = props)
        assertEquals(setOf("imei", "phone_number", "carrier_name", "iccid"), json.keys().asSequence().toSet())
        assertEquals("id", json.getString("imei"))
        assertEquals("carrier", json.getString("carrier_name"))
        assertEquals("phone", json.getString("phone_number"))
        assertEquals("sim", json.getString("iccid"))
        assertEquals(listOf("imei", "meid", "carrier", "phone", "iccid"), radio.calls)
        assertTrue(props.isEmpty())
    }

    @Test fun missingAndNullRadioFieldsStillEmitUnknownIdAndFourKeys() {
        val radio = Radio()
        val properties = mutableListOf<String>()
        val json = collect(radio, propertiesRead = properties)
        assertEquals("unknown", json.getString("imei"))
        assertEquals("", json.getString("carrier_name"))
        assertEquals("", json.getString("phone_number"))
        assertEquals("", json.getString("iccid"))
        assertEquals(4, json.length())
        assertEquals(listOf("ril.gsm.imei", "persist.radio.imei", "gsm.operator.alpha"), properties)
    }

    @Test fun emptyIdUsesBothPropertiesAndCarrierFallbackOnlyWhenBlank() {
        val radio = Radio().apply { id = ""; carrier = "" }
        val props = mutableListOf<String>()
        val json = collect(radio, mapOf("ril.gsm.imei" to "unknown", "persist.radio.imei" to "backup",
            "gsm.operator.alpha" to "operator"), props)
        assertEquals("backup", json.getString("imei"))
        assertEquals("operator", json.getString("carrier_name"))
        assertEquals(listOf("ril.gsm.imei", "persist.radio.imei", "gsm.operator.alpha"), props)
    }

    @Test fun permissionDeniedCarrierFallsBackWithoutLosingOtherValues() {
        val radio = Radio().apply { id = "id"; phone = "phone"; fail = "carrier" }
        val json = collect(radio, mapOf("gsm.operator.alpha" to "fallback"))
        assertEquals("fallback", json.getString("carrier_name"))
        assertEquals("id", json.getString("imei"))
        assertEquals("phone", json.getString("phone_number"))
        assertEquals(5, radio.calls.size)
    }

    @Test fun deniedOrUnsupportedAccessLeavesEveryOtherFieldIntact() {
        val calls = listOf("imei", "meid", "carrier", "phone", "iccid")
        for (field in listOf("imei", "meid", "phone", "iccid")) {
            for (problem in listOf(SecurityException("denied"), UnsupportedOperationException("no hardware"))) {
                val radio = Radio().apply {
                    id = "id"; cdma = "meid"; carrier = "carrier"; phone = "phone"; sim = "sim"
                    fail = field; failure = problem
                }
                val warnings = mutableListOf<Exception>()
                val json = collect(radio, mapOf("persist.radio.imei" to "backup"), warnings = warnings)
                assertEquals(calls, radio.calls)
                assertEquals(listOf(problem), warnings)
                assertEquals(if (field == "imei") "backup" else "id", json.getString("imei"))
                assertEquals("carrier", json.getString("carrier_name"))
                assertEquals(if (field == "phone") "" else "phone", json.getString("phone_number"))
                assertEquals(if (field == "iccid") "" else "sim", json.getString("iccid"))
            }
        }
    }

    @Test fun meidAloneDeterminesPresenceButIsNotReported() {
        val radio = Radio().apply { cdma = "CDMA" }
        val json = collect(radio)
        assertEquals("unknown", json.getString("imei"))
        assertFalse(json.has("meid"))
        assertEquals(4, json.length())
    }

    @Test fun propertyGetterFailureIsNotSilentlySwallowed() {
        val radio = Radio().apply { id = "" }
        val collector = TelephonyInventoryCollector(radio, { throw IllegalStateException("property read failed") },
            { first, _ -> first })
        assertThrows(IllegalStateException::class.java) { collector.collect() }
        assertEquals(listOf("imei"), radio.calls)
    }
}
