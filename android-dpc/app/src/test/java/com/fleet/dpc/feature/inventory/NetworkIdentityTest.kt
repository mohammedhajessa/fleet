package com.fleet.dpc.feature.inventory

import org.junit.Assert.*
import org.junit.Test

class NetworkIdentityTest {
    @Test fun prefersLocalInterfaceIPv4AndNormalizesMac() {
        val result = NetworkIdentity.snapshot(listOf("::1", "fe80::1", "2001:db8::2", "192.168.1.20"), "AA:BB:CC:DD:EE:00")
        assertEquals("192.168.1.20", result.getString("ip_address"))
        assertEquals("aa:bb:cc:dd:ee:00", result.getString("mac_address"))
    }
    @Test fun supportsIpv6AndMissingInterfaceMac() {
        val result = NetworkIdentity.snapshot(listOf("2001:db8::42"))
        assertEquals("2001:db8::42", result.getString("ip_address"))
        assertEquals("", result.getString("mac_address"))
    }
    @Test fun doesNotReportAndroidRedactionPlaceholdersAsRealMacs() {
        for (mac in listOf(null, "02:00:00:00:00:00", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "not a mac", "01:23:45:67:89:ab")) {
            assertEquals("", NetworkIdentity.snapshot(emptyList(), mac).getString("mac_address"))
            assertEquals("a2:12:34:56:78:90", NetworkIdentity.snapshot(emptyList(), mac, "a2:12:34:56:78:90").getString("mac_address"))
        }
    }
    @Test fun unknownAndSpecialAddressesDoNotCauseNetworkLookupsOrInventAnIp() {
        val result = NetworkIdentity.snapshot(listOf("example.invalid", "", "0.0.0.0", "127.0.0.1", "::", "::1", "fe80::1", "224.0.0.1"))
        assertEquals("", result.getString("ip_address"))
    }
}
