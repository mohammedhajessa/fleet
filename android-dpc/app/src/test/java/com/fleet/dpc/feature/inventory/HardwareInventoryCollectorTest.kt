package com.fleet.dpc.feature.inventory

import org.junit.Assert.*
import org.junit.Test

/** Pure fake source; Android Build and getprop behavior are only source-characterized. */
class HardwareInventoryCollectorTest {
    private class Source : HardwareInventorySource {
        val calls = mutableListOf<String>()
        var maker: String? = "maker"
        var productModel: String? = "model"
        var deviceName: String? = "device"
        var abis = arrayOf("arm64-v8a", "armeabi-v7a")
        var processors = 4
        var chipset: String? = "hardware"
        var boardName: String? = "board"
        var brandName: String? = "brand"
        var errorAt: String? = null
        private fun <T> read(name: String, value: T): T {
            calls += name
            if (errorAt == name) throw IllegalStateException("framework read failed")
            return value
        }
        override fun manufacturer() = read("manufacturer", maker)
        override fun model() = read("model", productModel)
        override fun device() = read("device", deviceName)
        override fun supportedAbis() = read("abis", abis)
        override fun cpuCount() = read("processors", processors)
        override fun hardware() = read("hardware", chipset)
        override fun board() = read("board", boardName)
        override fun brand() = read("brand", brandName)
    }

    @Test fun realMapperProducesExactNineKeysAndTypes() {
        val json = HardwareInventoryCollector(Source()).collect { "serial" }
        assertEquals(setOf("manufacturer", "model", "serial_number", "device_name", "cpu_type",
            "cpu_count", "hardware", "board", "brand"), json.keys().asSequence().toSet())
        assertEquals("serial", json.getString("serial_number"))
        assertEquals("arm64-v8a", json.getString("cpu_type"))
        assertEquals(4, json.getInt("cpu_count"))
    }

    @Test fun callbackRunsBetweenModelAndDeviceAndReadsOnce() {
        val source = Source()
        var serialReads = 0
        HardwareInventoryCollector(source).collect {
            source.calls += "serial"
            serialReads++
            "fallback"
        }
        assertEquals(1, serialReads)
        assertEquals(listOf("manufacturer", "model", "serial", "device", "abis", "processors",
            "hardware", "board", "brand"), source.calls)
    }

    @Test fun emptyAbisAndZeroProcessorCountAreNotRewritten() {
        val source = Source().apply { abis = emptyArray(); processors = 0 }
        val json = HardwareInventoryCollector(source).collect { "unknown" }
        assertEquals("", json.getString("cpu_type"))
        assertEquals(0, json.getInt("cpu_count"))
        assertEquals("unknown", json.getString("serial_number"))
    }

    @Test fun nullBuildFieldsOmitKeysAsJSONObjectPutPreviouslyDid() {
        val source = Source().apply { maker = null; productModel = null; deviceName = null; chipset = null; boardName = null; brandName = null }
        val json = HardwareInventoryCollector(source).collect { "serial" }
        for (key in listOf("manufacturer", "model", "device_name", "hardware", "board", "brand")) assertFalse(json.has(key))
        assertEquals(3, json.length())
    }

    @Test fun serialAndSourceFailuresPropagateAtSamePosition() {
        val serialSource = Source()
        assertThrows(SecurityException::class.java) {
            HardwareInventoryCollector(serialSource).collect { throw SecurityException("serial") }
        }
        assertEquals(listOf("manufacturer", "model"), serialSource.calls)
        val source = Source().apply { errorAt = "abis" }
        assertThrows(IllegalStateException::class.java) { HardwareInventoryCollector(source).collect { "serial" } }
        assertEquals(listOf("manufacturer", "model", "device", "abis"), source.calls)
    }
}
