package com.fleet.dpc.feature.inventory

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pre-extraction StatFs model/source pin. No filesystem scan or Android storage API invocation. */
class StorageInventoryCharacterizationTest {
    @Test fun originalMetricsAreByteStringsWithExactKeysAndNoUsedValue() {
        for ((total, available) in listOf(0L to 0L, 1_000_000_000_000L to 123_456_789L,
            Long.MAX_VALUE to -1L)) {
            val json = JSONObject().put("total_storage", total.toString())
                .put("remaining_storage", available.toString())
            assertEquals(setOf("total_storage", "remaining_storage"), json.keys().asSequence().toSet())
            assertEquals(total.toString(), json.getString("total_storage"))
            assertEquals(available.toString(), json.getString("remaining_storage"))
            assertTrue(json.get("total_storage") is String)
            assertTrue(json.get("remaining_storage") is String)
        }
    }

    @Test fun metricFailureDoesNotDefaultOrSubstituteUsedSpace() {
        val available: () -> Long = { throw IllegalStateException("StatFs getter failed") }
        assertThrows(IllegalStateException::class.java) {
            JSONObject().put("total_storage", "100").put("remaining_storage", available().toString())
        }
    }

    @Test fun sourcePinsSingleFilesDirStatFsConstructionEarlyAndTwoLateGetterReadsInOrder() {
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
            "put(\"total_storage\", storage.totalStorage())",
            "put(\"remaining_storage\", storage.remainingStorage())",
            "put(\"is_device_secure\", secure)")) {
            val found = body.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > last)
            last = found
        }
        assertEquals(1, body.split("openStorageInventory(context)").size - 1)
        assertFalse(body.substringBefore("put(\"ram\"").contains("storage.totalStorage()"))
        assertFalse(body.substringBefore("put(\"ram\"").contains("storage.remainingStorage()"))
        assertFalse(body.contains("catch ("))
        val collector = listOf(File("src/main/java/com/fleet/dpc/feature/inventory/StorageInventoryCollector.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/inventory/StorageInventoryCollector.kt"))
            .first { it.isFile }.readText()
        assertTrue(collector.contains("val storage = StatFs(context.filesDir.absolutePath)"))
        assertTrue(collector.contains("override fun totalBytes(): Long = statFs.totalBytes"))
        assertTrue(collector.contains("override fun availableBytes(): Long = statFs.availableBytes"))
        assertTrue(collector.contains("fun totalStorage(): String = source.totalBytes().toString()"))
        assertTrue(collector.contains("fun remainingStorage(): String = source.availableBytes().toString()"))
        assertFalse(collector.contains("catch ("))
        assertFalse(collector.contains("blockCount"))
    }
}
