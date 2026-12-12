package com.fleet.dpc.feature.inventory

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Original OS version fields, characterized before moving production code. */
class OsInventoryCharacterizationTest {
    private fun original(release: String?, sdk: Int, patch: String?): JSONObject = JSONObject().apply {
        put("android_version", release)
        put("api_level", sdk)
        put("security_patch_level", patch)
    }

    @Test fun existingKeysAndTypesAreUnchanged() {
        val json = original("14", 34, "2026-10-05")
        assertEquals(setOf("android_version", "api_level", "security_patch_level"), json.keys().asSequence().toSet())
        assertEquals("14", json.getString("android_version"))
        assertEquals(34, json.getInt("api_level"))
        assertTrue(json.get("api_level") is Int)
        assertEquals("2026-10-05", json.getString("security_patch_level"))
    }

    @Test fun nullAndEmptyValuesFollowJSONObjectPutWithoutAddedFallback() {
        val missing = original(null, 0, null)
        assertEquals(setOf("api_level"), missing.keys().asSequence().toSet())
        assertEquals(0, missing.getInt("api_level"))
        val empty = original("", -1, "")
        assertEquals("", empty.getString("android_version"))
        assertEquals(-1, empty.getInt("api_level"))
        assertEquals("", empty.getString("security_patch_level"))
    }

    @Test fun sourcePinsLateConsecutiveMappingBetweenTelephonyCollectionAndIdentityBuildField() {
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt")).first { it.isFile }.readText()
        val os = src.substringAfter("fun buildOsInfo(context: Context): JSONObject {")
            .substringBefore("fun hasAllFilesAccess(): Boolean")
        var previous = -1
        for (marker in listOf("val memoryInfo = openMemoryInventory(context)",
            "val storage = openStorageInventory(context)",
            "val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager",
            "val secure = isDeviceSecure(context)",
            "val telephony = collectTelephonyInfo(context, ::getSystemProperty)",
            "return JSONObject().apply {",
            "collectOsVersionFields(this)",
            "put(\"build_fingerprint\", Build.FINGERPRINT)",
            "put(\"bootloader_version\", firstNonUnknown(Build.BOOTLOADER, getSystemProperty(\"ro.boot.bootloader\")))",
            "put(\"device_kernel_version\", safeGet(System.getProperty(\"os.version\")))",
            "put(\"encryption_status\", encryptionStatus)",
            "put(\"ram\", memoryInfo.ram())")) {
            val position = os.indexOf(marker)
            assertTrue("missing/reordered: $marker", position > previous)
            previous = position
        }
        assertFalse(os.contains("catch ("))
        val collector = listOf(File("src/main/java/com/fleet/dpc/feature/inventory/OsInventoryCollector.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/inventory/OsInventoryCollector.kt"))
            .first { it.isFile }.readText()
        assertTrue(collector.contains("override fun release(): String? = Build.VERSION.RELEASE"))
        assertTrue(collector.contains("override fun sdkInt(): Int = Build.VERSION.SDK_INT"))
        assertTrue(collector.contains("override fun securityPatch(): String? = Build.VERSION.SECURITY_PATCH"))
        val mapper = collector.substringAfter("internal class OsInventoryCollector(")
        var mappingPosition = -1
        for (marker in listOf("json.put(\"android_version\", source.release())",
            "json.put(\"api_level\", source.sdkInt())",
            "json.put(\"security_patch_level\", source.securityPatch())")) {
            val position = mapper.indexOf(marker)
            assertTrue("missing/reordered: $marker", position > mappingPosition)
            mappingPosition = position
        }
        assertFalse(collector.contains("Build.VERSION_CODES"))
        assertFalse(collector.contains("catch ("))
        assertTrue(src.contains("put(\"os_info\", buildOsInfo(context))"))
        val heartbeat = listOf(File("src/main/java/com/fleet/dpc/feature/heartbeat/Heartbeat.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/heartbeat/Heartbeat.kt")).first { it.isFile }.readText()
        assertTrue(heartbeat.contains("osInfo = { EnrollmentWorker.buildOsInfo(context) }"))
        val heartbeatRequest = listOf(File("src/main/java/com/fleet/dpc/feature/heartbeat/HeartbeatRequest.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/heartbeat/HeartbeatRequest.kt"))
            .first { it.isFile }.readText()
        assertTrue(heartbeatRequest.contains("put(\"os_info\", osInfo())"))
    }

    @Test fun errorsInSequentialGetterCallsAreNotSwallowed() {
        val reads = mutableListOf<String>()
        val release = { reads += "release"; "14" }
        val sdk: () -> Int = { reads += "sdk"; throw SecurityException("SDK read") }
        assertThrows(SecurityException::class.java) {
            JSONObject().apply {
                put("android_version", release())
                put("api_level", sdk())
                put("security_patch_level", "2026-10-05")
            }
        }
        assertEquals(listOf("release", "sdk"), reads)
    }
}
