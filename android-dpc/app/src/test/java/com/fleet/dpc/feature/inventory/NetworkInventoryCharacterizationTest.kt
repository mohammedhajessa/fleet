package com.fleet.dpc.feature.inventory

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pre-extraction model/source pin: no real Wi-Fi or internet access. */
class NetworkInventoryCharacterizationTest {
    private fun intToIp(ip: Int) = "${ip and 0xFF}.${ip shr 8 and 0xFF}.${ip shr 16 and 0xFF}.${ip shr 24 and 0xFF}"

    private fun legacy(
        hasWifiManager: Boolean = true, enabled: () -> Boolean = { true }, networkId: Int? = 1,
        ssid: String? = "\"Fleet\"", ip: Int? = 0x04030201, link: Int? = 72, rssi: Int? = -42, frequency: Int? = 2412,
    ): JSONObject {
        if (!hasWifiManager) return JSONObject()
        return JSONObject().apply {
            put("wifi_enabled", enabled())
            put("wifi_connected", networkId != null)
            put("wifi_ssid", ssid?.removeSurrounding("\"") ?: "")
            put("wifi_ip", ip?.let { intToIp(it) } ?: "")
            put("wifi_link_speed", link ?: 0)
            put("wifi_rssi", rssi ?: 0)
            put("wifi_frequency", frequency ?: 0)
        }
    }

    @Test fun normalWifiEmitsExactSevenKeysAndRawNumbers() {
        val json = legacy()
        assertEquals(setOf("wifi_enabled", "wifi_connected", "wifi_ssid", "wifi_ip", "wifi_link_speed",
            "wifi_rssi", "wifi_frequency"), json.keys().asSequence().toSet())
        assertTrue(json.getBoolean("wifi_enabled"))
        assertTrue(json.getBoolean("wifi_connected"))
        assertEquals("Fleet", json.getString("wifi_ssid"))
        assertEquals("1.2.3.4", json.getString("wifi_ip"))
        assertEquals(-42, json.getInt("wifi_rssi"))
        assertEquals(2412, json.getInt("wifi_frequency"))
    }

    @Test fun absentWifiManagerAndMissingConnectionInfoKeepDifferentShapes() {
        assertEquals(0, legacy(hasWifiManager = false).length())
        val empty = legacy(enabled = { false }, networkId = null, ssid = null, ip = null,
            link = null, rssi = null, frequency = null)
        assertEquals(7, empty.length())
        assertFalse(empty.getBoolean("wifi_enabled"))
        assertFalse(empty.getBoolean("wifi_connected"))
        assertEquals("", empty.getString("wifi_ssid"))
        assertEquals("", empty.getString("wifi_ip"))
        for (key in listOf("wifi_link_speed", "wifi_rssi", "wifi_frequency")) assertEquals(0, empty.getInt(key))
        assertEquals(0, JSONObject().put("network", legacy(hasWifiManager = false)).getJSONObject("network").length())
    }

    @Test fun networkIdMinusOneAndIpZeroAreStillReportedNotNormalized() {
        val unknown = legacy(enabled = { false }, networkId = -1, ssid = "<unknown ssid>", ip = 0)
        assertTrue(unknown.getBoolean("wifi_connected"))
        assertFalse(unknown.getBoolean("wifi_enabled"))
        assertEquals("<unknown ssid>", unknown.getString("wifi_ssid"))
        assertEquals("0.0.0.0", unknown.getString("wifi_ip"))
        assertEquals("255.0.0.128", legacy(ip = 0x800000ff.toInt()).getString("wifi_ip"))
        assertEquals("\"unbalanced", legacy(ssid = "\"unbalanced").getString("wifi_ssid"))
    }

    @Test fun wifiErrorsPropagateWithoutPermissionFallbackAndSourcePinsSixQueries() {
        assertThrows(SecurityException::class.java) {
            legacy(enabled = { throw SecurityException("Wi-Fi permission denied") })
        }
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt")).first { it.isFile }.readText()
        val body = listOf(File("src/main/java/com/fleet/dpc/feature/inventory/NetworkInventoryCollector.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/inventory/NetworkInventoryCollector.kt"))
            .first { it.isFile }.readText()
        val mapper = body.substringAfter("internal class NetworkInventoryCollector(")
        var previous = -1
        for (marker in listOf("put(\"wifi_enabled\", source.wifiEnabled())",
            "put(\"wifi_connected\", source.networkId() != null)",
            "put(\"wifi_ssid\", source.ssid()?.removeSurrounding(\"\\\"\") ?: \"\")",
            "put(\"wifi_ip\", source.ipAddress()?.let { intToIp(it) } ?: \"\")",
            "put(\"wifi_link_speed\", source.linkSpeed() ?: 0)",
            "put(\"wifi_rssi\", source.rssi() ?: 0)",
            "put(\"wifi_frequency\", source.frequency() ?: 0)")) {
            val found = mapper.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > previous)
            previous = found
        }
        assertEquals(6, body.split("wifi.connectionInfo?.").size - 1)
        assertTrue(body.contains("context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return JSONObject()"))
        assertTrue(body.contains("override fun wifiEnabled(): Boolean = wifi.isWifiEnabled"))
        assertFalse(body.contains("catch ("))
        assertFalse(body.contains("Build.VERSION.SDK_INT"))
        assertTrue(body.contains("\"\${ip and 0xFF}.\${ip shr 8 and 0xFF}.\${ip shr 16 and 0xFF}.\${ip shr 24 and 0xFF}\""))
        assertTrue(src.indexOf("put(\"network\", collectNetworkInfo(context))") > src.indexOf("put(\"battery\", collectBatteryInfo(context))"))
    }
}
