package com.fleet.dpc.feature.inventory

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pre-extraction source pin and model; not Android Build or enrollment execution. */
class HardwareInventoryCharacterizationTest {
    private fun serial(build: String?, property: String?): String =
        listOf(build, property).firstOrNull { !it.isNullOrBlank() && it != "unknown" } ?: "unknown"

    private fun legacy(
        manufacturer: String? = "maker", model: String? = "model", buildSerial: String? = "serial",
        propertySerial: String? = "fallback", device: String? = "device", abis: List<String> = listOf("arm64-v8a"),
        cpuCount: Int = 8, hardware: String? = "hardware", board: String? = "board", brand: String? = "brand",
    ): JSONObject = JSONObject().apply {
        put("manufacturer", manufacturer)
        put("model", model)
        put("serial_number", serial(buildSerial, propertySerial))
        put("device_name", device)
        put("cpu_type", abis.firstOrNull().orEmpty())
        put("cpu_count", cpuCount)
        put("hardware", hardware)
        put("board", board)
        put("brand", brand)
    }

    @Test fun originalKeysAndPrimitiveTypes() {
        val json = legacy()
        assertEquals(setOf("manufacturer", "model", "serial_number", "device_name", "cpu_type",
            "cpu_count", "hardware", "board", "brand"), json.keys().asSequence().toSet())
        assertEquals("maker", json.getString("manufacturer"))
        assertEquals("serial", json.getString("serial_number"))
        assertEquals("arm64-v8a", json.getString("cpu_type"))
        assertEquals(8, json.getInt("cpu_count"))
    }

    @Test fun missingOrUnknownSerialFallsBackButCaseIsPreserved() {
        assertEquals("property", legacy(buildSerial = "unknown", propertySerial = "property").getString("serial_number"))
        assertEquals("unknown", legacy(buildSerial = "", propertySerial = null).getString("serial_number"))
        assertEquals("UNKNOWN", legacy(buildSerial = "UNKNOWN").getString("serial_number"))
        assertEquals("unknown", legacy(buildSerial = "  ", propertySerial = "  ").getString("serial_number"))
    }

    @Test fun emptyAbisAndNullBuildFieldsKeepLegacyJsonNullSemantics() {
        val empty = legacy(abis = emptyList())
        assertEquals("", empty.getString("cpu_type"))
        val missing = legacy(manufacturer = null, device = null, model = null, brand = null)
        // org.json.JSONObject.put(name, null) removes the key rather than writing JSON null.
        for (key in listOf("manufacturer", "device_name", "model", "brand")) assertFalse(missing.has(key))
        assertEquals(5, missing.length())
    }

    @Test fun sourcePinsCallOrderEagerPropertyReadAndIdentityBoundary() {
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt")).first { it.isFile }.readText()
        val body = listOf(File("src/main/java/com/fleet/dpc/feature/inventory/HardwareInventoryCollector.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/inventory/HardwareInventoryCollector.kt"))
            .first { it.isFile }.readText()
        var previous = -1
        val mapper = body.substringAfter("internal class HardwareInventoryCollector(")
        for (marker in listOf("put(\"manufacturer\", source.manufacturer())", "put(\"model\", source.model())",
            "put(\"serial_number\", serialNumber())", "put(\"device_name\", source.device())",
            "put(\"cpu_type\", source.supportedAbis().firstOrNull().orEmpty())",
            "put(\"cpu_count\", source.cpuCount())", "put(\"hardware\", source.hardware())",
            "put(\"board\", source.board())", "put(\"brand\", source.brand())")) {
            val found = mapper.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > previous)
            previous = found
        }
        assertFalse(body.contains("catch ("))
        assertFalse(body.contains("Build.VERSION.SDK_INT"))
        assertTrue(body.contains("override fun supportedAbis(): Array<String> = Build.SUPPORTED_ABIS"))
        assertTrue(body.contains("override fun cpuCount(): Int = Runtime.getRuntime().availableProcessors()"))
        assertTrue(src.contains("fun buildHardwareInfo(context: Context): JSONObject {\n        return collectHardwareInfo {\n            firstNonUnknown(readDeviceSerial(), Build.SERIAL, getSystemProperty(\"ro.serialno\"))"))
        assertTrue(src.contains("val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)"))
        assertTrue(src.contains("return \"android-\${Build.FINGERPRINT.hashCode()}\""))
        assertTrue(src.contains("Runtime.getRuntime().exec(arrayOf(\"/system/bin/getprop\", key))"))
    }
}
