package com.fleet.dpc.feature.inventory

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Original RAM model/source guard, run before changing EnrollmentWorker. No Android service is invoked. */
class MemoryInventoryCharacterizationTest {
    @Test fun normalAndZeroAndLargeRamAreDecimalStringsNotMegabytes() {
        for (value in listOf(0L, 8_589_934_592L, Long.MAX_VALUE)) {
            val info = JSONObject().put("ram", value.toString())
            assertEquals(setOf("ram"), info.keys().asSequence().toSet())
            assertEquals(value.toString(), info.getString("ram"))
            assertTrue(info.get("ram") is String)
        }
    }

    @Test fun unexpectedValuesAndGetterFailuresHaveNoDefaultOrCatch() {
        assertEquals("-1", JSONObject().put("ram", (-1L).toString()).getString("ram"))
        val total: () -> Long = { throw SecurityException("memory info failed") }
        assertThrows(SecurityException::class.java) { JSONObject().put("ram", total().toString()) }
    }

    @Test fun originalSourcePinsEarlyFillAndLateReadBetweenEncryptionAndStorage() {
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt")).first { it.isFile }.readText()
        val body = src.substringAfter("fun buildOsInfo(context: Context): JSONObject {")
            .substringBefore("fun hasAllFilesAccess(): Boolean")
        var last = -1
        for (marker in listOf("val memoryInfo = openMemoryInventory(context)",
            "val storage = openStorageInventory(context)",
            "val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager",
            "val secure = isDeviceSecure(context)", "val telephony = collectTelephonyInfo(context, ::getSystemProperty)",
            "put(\"encryption_status\", encryptionStatus)", "put(\"ram\", memoryInfo.ram())",
            "put(\"total_storage\", storage.totalStorage())")) {
            val found = body.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > last)
            last = found
        }
        assertFalse(body.substringBefore("put(\"ram\"").contains("memoryInfo.ram()"))
        assertFalse(body.contains("catch ("))
        val collector = listOf(File("src/main/java/com/fleet/dpc/feature/inventory/MemoryInventoryCollector.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/inventory/MemoryInventoryCollector.kt"))
            .first { it.isFile }.readText()
        assertTrue(collector.contains("val memoryInfo = ActivityManager.MemoryInfo()"))
        assertTrue(collector.contains("(context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memoryInfo)"))
        assertTrue(collector.contains("override fun totalMem(): Long = memoryInfo.totalMem"))
        assertTrue(collector.contains("fun ram(): String = source.totalMem().toString()"))
        assertFalse(collector.contains("catch ("))
    }
}
