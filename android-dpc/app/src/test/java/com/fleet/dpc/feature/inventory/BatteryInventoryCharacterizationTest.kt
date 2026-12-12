package com.fleet.dpc.feature.inventory

import android.os.BatteryManager
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pre-extraction model and source pin, not a test of real Android BatteryManager. */
class BatteryInventoryCharacterizationTest {
    private fun legacyModel(
        capacity: () -> Int = { 80 },
        propertyStatus: () -> Int = { BatteryManager.BATTERY_STATUS_CHARGING },
        hasManager: Boolean = true,
        sticky: Map<String, Any>? = emptyMap(),
    ): JSONObject {
        if (!hasManager) return JSONObject()
        fun intExtra(key: String) = sticky?.get(key) as? Int ?: -1
        fun boolExtra(key: String) = sticky?.get(key) as? Boolean ?: false
        fun stringExtra(key: String) = sticky?.get(key) as? String ?: ""
        return JSONObject().apply {
            put("level", capacity())
            put("charging", propertyStatus() == BatteryManager.BATTERY_STATUS_CHARGING)
            put("health", intExtra(BatteryManager.EXTRA_HEALTH))
            put("temperature", intExtra(BatteryManager.EXTRA_TEMPERATURE))
            put("voltage", intExtra(BatteryManager.EXTRA_VOLTAGE))
            put("technology", stringExtra(BatteryManager.EXTRA_TECHNOLOGY))
            put("plugged", intExtra(BatteryManager.EXTRA_PLUGGED))
            put("present", boolExtra(BatteryManager.EXTRA_PRESENT))
            put("status", intExtra(BatteryManager.EXTRA_STATUS))
            put("scale", intExtra(BatteryManager.EXTRA_SCALE))
        }
    }

    @Test fun normalBatteryIncludesOnlyTenKeysWithOriginalTypesAndUnits() {
        val battery = legacyModel(sticky = mapOf(
            BatteryManager.EXTRA_HEALTH to 2, BatteryManager.EXTRA_TEMPERATURE to 315,
            BatteryManager.EXTRA_VOLTAGE to 4180, BatteryManager.EXTRA_TECHNOLOGY to "Li-ion",
            BatteryManager.EXTRA_PLUGGED to 1, BatteryManager.EXTRA_PRESENT to true,
            BatteryManager.EXTRA_STATUS to BatteryManager.BATTERY_STATUS_FULL, BatteryManager.EXTRA_SCALE to 100,
        ))
        assertEquals(setOf("level", "charging", "health", "temperature", "voltage", "technology",
            "plugged", "present", "status", "scale"), battery.keys().asSequence().toSet())
        assertEquals(80, battery.getInt("level"))
        assertTrue(battery.getBoolean("charging")) // property status, NOT sticky intent status
        assertEquals(315, battery.getInt("temperature")) // raw Android extra, no conversion
        assertEquals(4180, battery.getInt("voltage"))
        assertEquals("Li-ion", battery.getString("technology"))
        assertEquals(BatteryManager.BATTERY_STATUS_FULL, battery.getInt("status"))
    }

    @Test fun absentManagerVsNullOrEmptyStickyHaveDifferentJsonShapes() {
        assertEquals(0, legacyModel(hasManager = false).length())
        for (sticky in listOf(null, emptyMap<String, Any>())) {
            val battery = legacyModel(sticky = sticky)
            assertEquals(10, battery.length())
            assertEquals(listOf(-1, -1, -1, -1, -1, -1),
                listOf("health", "temperature", "voltage", "plugged", "status", "scale").map(battery::getInt))
            assertEquals("", battery.getString("technology"))
            assertFalse(battery.getBoolean("present"))
        }
        // The parent still emits "battery": {} if BatteryManager is unavailable.
        assertEquals(0, JSONObject().put("battery", legacyModel(hasManager = false))
            .getJSONObject("battery").length())
    }

    @Test fun fullAndUnknownPropertyStatusAreNotReportedAsChargingAndErrorsPropagate() {
        for (value in listOf(BatteryManager.BATTERY_STATUS_FULL, -1)) {
            assertFalse(legacyModel(propertyStatus = { value }).getBoolean("charging"))
        }
        assertEquals(Int.MIN_VALUE, legacyModel(capacity = { Int.MIN_VALUE }).getInt("level"))
        assertThrows(SecurityException::class.java) { legacyModel(capacity = { throw SecurityException("restricted") }) }
        assertThrows(IllegalStateException::class.java) {
            legacyModel(propertyStatus = { throw IllegalStateException("framework") })
        }
    }

    @Test fun sourcePinsCallOrderAllExtraDefaultsAndNoSdkGuardOrCatch() {
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt")).first { it.isFile }.readText()
        val os = src.substringAfter("fun buildOsInfo(context: Context): JSONObject {")
            .substringBefore("private fun buildNetworkInfo(context: Context): JSONObject {")
        val body = listOf(File("src/main/java/com/fleet/dpc/feature/inventory/BatteryInventoryCollector.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/inventory/BatteryInventoryCollector.kt"))
            .first { it.isFile }.readText()
        var previous = -1
        for (marker in listOf("context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return JSONObject()",
            "context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))",
            "put(\"level\", source.property(BatteryManager.BATTERY_PROPERTY_CAPACITY))",
            "put(\"charging\", source.property(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING)",
            "put(\"health\", source.intExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1)",
            "put(\"temperature\", source.intExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1)",
            "put(\"voltage\", source.intExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1)",
            "put(\"technology\", source.stringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: \"\")",
            "put(\"plugged\", source.intExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1)",
            "put(\"present\", source.booleanExtra(BatteryManager.EXTRA_PRESENT, false) ?: false)",
            "put(\"status\", source.intExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1)",
            "put(\"scale\", source.intExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1)")) {
            val found = body.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > previous)
            previous = found
        }
        assertFalse(body.contains("catch ("))
        assertFalse(body.contains("Build.VERSION"))
        assertTrue(body.contains("override fun property(id: Int): Int = battery.getIntProperty(id)"))
        assertTrue(body.contains("override fun intExtra(key: String, default: Int): Int? = sticky?.getIntExtra(key, default)"))
        assertTrue(body.contains("override fun booleanExtra(key: String, default: Boolean): Boolean? = sticky?.getBooleanExtra(key, default)"))
        assertTrue(os.indexOf("put(\"battery\", collectBatteryInfo(context))") > os.indexOf("put(\"telephony_infos\""))
        assertTrue(os.indexOf("put(\"network\", collectNetworkInfo(context))") > os.indexOf("put(\"battery\""))
    }
}
