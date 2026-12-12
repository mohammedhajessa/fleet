package com.fleet.dpc.feature.inventory

import android.os.BatteryManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** JVM fake: tests JSON mapping/order, not Android broadcasts or hardware readings. */
class BatteryInventoryCollectorTest {
    private class Source : BatteryInventorySource {
        val calls = mutableListOf<String>()
        val properties = mutableMapOf<Int, Int>()
        val extras = mutableMapOf<String, Any>()
        var missingSticky = false
        var errorAt: String? = null

        private fun read(key: String) {
            calls += key
            if (errorAt == key) throw SecurityException("restricted")
        }

        override fun property(id: Int): Int {
            read("property:$id")
            return properties[id] ?: Int.MIN_VALUE
        }
        override fun intExtra(key: String, default: Int): Int? {
            read("int:$key:$default")
            return if (missingSticky) null else extras[key] as? Int ?: default
        }
        override fun stringExtra(key: String): String? {
            read("string:$key")
            return if (missingSticky) null else extras[key] as? String
        }
        override fun booleanExtra(key: String, default: Boolean): Boolean? {
            read("boolean:$key:$default")
            return if (missingSticky) null else extras[key] as? Boolean ?: default
        }
    }

    @Test fun normalValuesMapToTenOriginalJsonFields() {
        val source = Source().apply {
            properties[BatteryManager.BATTERY_PROPERTY_CAPACITY] = 81
            properties[BatteryManager.BATTERY_PROPERTY_STATUS] = BatteryManager.BATTERY_STATUS_CHARGING
            extras[BatteryManager.EXTRA_HEALTH] = 2
            extras[BatteryManager.EXTRA_TEMPERATURE] = 328
            extras[BatteryManager.EXTRA_VOLTAGE] = 4160
            extras[BatteryManager.EXTRA_TECHNOLOGY] = "Li-ion"
            extras[BatteryManager.EXTRA_PLUGGED] = 2
            extras[BatteryManager.EXTRA_PRESENT] = true
            extras[BatteryManager.EXTRA_STATUS] = BatteryManager.BATTERY_STATUS_FULL
            extras[BatteryManager.EXTRA_SCALE] = 100
        }
        val json = BatteryInventoryCollector(source).collect()
        assertEquals(setOf("level", "charging", "health", "temperature", "voltage", "technology",
            "plugged", "present", "status", "scale"), json.keys().asSequence().toSet())
        assertEquals(81, json.getInt("level"))
        assertTrue(json.getBoolean("charging")) // based only on property status, not EXTRA_STATUS
        assertEquals(328, json.getInt("temperature")) // raw extra; no conversion
        assertEquals(4160, json.getInt("voltage"))
        assertEquals("Li-ion", json.getString("technology"))
        assertEquals(2, json.getInt("plugged"))
        assertTrue(json.getBoolean("present"))
        assertEquals(BatteryManager.BATTERY_STATUS_FULL, json.getInt("status"))
        assertEquals(100, json.getInt("scale"))
    }

    @Test fun nullStickyStillReportsTenKeysWithOriginalDefaults() {
        val source = Source().apply { missingSticky = true }
        val json = BatteryInventoryCollector(source).collect()
        assertEquals(10, json.length())
        assertEquals(Int.MIN_VALUE, json.getInt("level"))
        assertFalse(json.getBoolean("charging"))
        for (key in listOf("health", "temperature", "voltage", "plugged", "status", "scale")) {
            assertEquals(key, -1, json.getInt(key))
        }
        assertEquals("", json.getString("technology"))
        assertFalse(json.getBoolean("present"))
        assertEquals(10, source.calls.size) // a null sticky still follows the same mapping path
    }

    @Test fun absentExtrasAndNullTechnologyKeepDefaults() {
        val json = BatteryInventoryCollector(Source().apply {
            properties[BatteryManager.BATTERY_PROPERTY_CAPACITY] = 0
            properties[BatteryManager.BATTERY_PROPERTY_STATUS] = BatteryManager.BATTERY_STATUS_FULL
        }).collect()
        assertEquals(0, json.getInt("level"))
        assertFalse(json.getBoolean("charging"))
        assertEquals("", json.getString("technology"))
        assertEquals(-1, json.getInt("health"))
        assertEquals(10, json.length())
    }

    @Test fun propertyAndExtraReadsOccurExactlyOnceInPreviousOrder() {
        val source = Source()
        BatteryInventoryCollector(source).collect()
        assertEquals(listOf(
            "property:${BatteryManager.BATTERY_PROPERTY_CAPACITY}",
            "property:${BatteryManager.BATTERY_PROPERTY_STATUS}",
            "int:${BatteryManager.EXTRA_HEALTH}:-1", "int:${BatteryManager.EXTRA_TEMPERATURE}:-1",
            "int:${BatteryManager.EXTRA_VOLTAGE}:-1", "string:${BatteryManager.EXTRA_TECHNOLOGY}",
            "int:${BatteryManager.EXTRA_PLUGGED}:-1", "boolean:${BatteryManager.EXTRA_PRESENT}:false",
            "int:${BatteryManager.EXTRA_STATUS}:-1", "int:${BatteryManager.EXTRA_SCALE}:-1",
        ), source.calls)
    }

    @Test fun errorsFromEitherBatteryPropertyOrBroadcastAreNotSilenced() {
        val property = Source().apply { errorAt = "property:${BatteryManager.BATTERY_PROPERTY_STATUS}" }
        assertThrows(SecurityException::class.java) { BatteryInventoryCollector(property).collect() }
        assertEquals(2, property.calls.size)
        val extra = Source().apply { errorAt = "int:${BatteryManager.EXTRA_TEMPERATURE}:-1" }
        assertThrows(SecurityException::class.java) { BatteryInventoryCollector(extra).collect() }
        assertEquals(4, extra.calls.size)
    }

    @Test fun batteryIsAlwaysAnObjectWhenEmbeddedInOsPayload() {
        val os = JSONObject().put("battery", BatteryInventoryCollector(Source()).collect())
        assertEquals(10, os.getJSONObject("battery").length())
    }
}
