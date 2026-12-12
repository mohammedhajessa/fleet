package com.fleet.dpc.feature.inventory

import org.junit.Assert.*
import org.junit.Test

/** Fake Wi-Fi reads; does not access network hardware, permissions or internet. */
class NetworkInventoryCollectorTest {
    private class Source : NetworkInventorySource {
        val calls = mutableListOf<String>()
        var enabled = true
        var id: Int? = 1
        var name: String? = "\"Test Wi-Fi\""
        var ip: Int? = 0x04030201
        var speed: Int? = 54
        var strength: Int? = -65
        var band: Int? = 2412
        var errorAt: String? = null
        private fun <T> read(key: String, value: T): T {
            calls += key
            if (errorAt == key) throw SecurityException("Wi-Fi read denied")
            return value
        }
        override fun wifiEnabled() = read("enabled", enabled)
        override fun networkId() = read("networkId", id)
        override fun ssid() = read("ssid", name)
        override fun ipAddress() = read("ip", ip)
        override fun linkSpeed() = read("linkSpeed", speed)
        override fun rssi() = read("rssi", strength)
        override fun frequency() = read("frequency", band)
    }

    @Test fun mapsSevenExactKeysAndRawValues() {
        val json = NetworkInventoryCollector(Source()).collect()
        assertEquals(setOf("wifi_enabled", "wifi_connected", "wifi_ssid", "wifi_ip", "wifi_link_speed",
            "wifi_rssi", "wifi_frequency"), json.keys().asSequence().toSet())
        assertTrue(json.getBoolean("wifi_enabled"))
        assertTrue(json.getBoolean("wifi_connected"))
        assertEquals("Test Wi-Fi", json.getString("wifi_ssid"))
        assertEquals("1.2.3.4", json.getString("wifi_ip"))
        assertEquals(54, json.getInt("wifi_link_speed"))
        assertEquals(-65, json.getInt("wifi_rssi"))
        assertEquals(2412, json.getInt("wifi_frequency"))
    }

    @Test fun nullConnectionFieldsRetainSevenKeysAndOriginalDefaults() {
        val source = Source().apply { enabled = false; id = null; name = null; ip = null; speed = null; strength = null; band = null }
        val json = NetworkInventoryCollector(source).collect()
        assertEquals(7, json.length())
        assertFalse(json.getBoolean("wifi_enabled"))
        assertFalse(json.getBoolean("wifi_connected"))
        assertEquals("", json.getString("wifi_ssid"))
        assertEquals("", json.getString("wifi_ip"))
        for (key in listOf("wifi_link_speed", "wifi_rssi", "wifi_frequency")) assertEquals(0, json.getInt(key))
    }

    @Test fun minusOneNetworkIdIsStillConnectedEvenWhenWifiDisabled() {
        val json = NetworkInventoryCollector(Source().apply { enabled = false; id = -1; name = "<unknown ssid>"; ip = 0 }).collect()
        assertFalse(json.getBoolean("wifi_enabled"))
        assertTrue(json.getBoolean("wifi_connected"))
        assertEquals("<unknown ssid>", json.getString("wifi_ssid"))
        assertEquals("0.0.0.0", json.getString("wifi_ip"))
    }

    @Test fun quotedAndSignedAddressMappingMatchesLegacyByteOrder() {
        val source = Source().apply { name = "\"one\""; ip = 0x800000ff.toInt() }
        assertEquals("255.0.0.128", NetworkInventoryCollector(source).collect().getString("wifi_ip"))
        source.name = "\"open"
        assertEquals("\"open", NetworkInventoryCollector(source).collect().getString("wifi_ssid"))
    }

    @Test fun eachConnectionFieldIsReadOnceInOrderAndErrorsPropagate() {
        val source = Source()
        NetworkInventoryCollector(source).collect()
        assertEquals(listOf("enabled", "networkId", "ssid", "ip", "linkSpeed", "rssi", "frequency"), source.calls)
        val denied = Source().apply { errorAt = "ssid" }
        assertThrows(SecurityException::class.java) { NetworkInventoryCollector(denied).collect() }
        assertEquals(listOf("enabled", "networkId", "ssid"), denied.calls)
        val noPermission = Source().apply { errorAt = "enabled" }
        assertThrows(SecurityException::class.java) { NetworkInventoryCollector(noPermission).collect() }
        assertEquals(listOf("enabled"), noPermission.calls)
    }
}
