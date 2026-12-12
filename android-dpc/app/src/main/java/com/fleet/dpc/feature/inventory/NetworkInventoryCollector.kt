package com.fleet.dpc.feature.inventory

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONObject

/** Retains one independent connectionInfo access per field; no transport or traffic monitoring. */
internal interface NetworkInventorySource {
    fun wifiEnabled(): Boolean
    fun networkId(): Int?
    fun ssid(): String?
    fun ipAddress(): Int?
    fun linkSpeed(): Int?
    fun rssi(): Int?
    fun frequency(): Int?
}

private class AndroidNetworkInventorySource(private val wifi: WifiManager) : NetworkInventorySource {
    override fun wifiEnabled(): Boolean = wifi.isWifiEnabled
    override fun networkId(): Int? = wifi.connectionInfo?.networkId
    override fun ssid(): String? = wifi.connectionInfo?.ssid
    override fun ipAddress(): Int? = wifi.connectionInfo?.ipAddress
    override fun linkSpeed(): Int? = wifi.connectionInfo?.linkSpeed
    override fun rssi(): Int? = wifi.connectionInfo?.rssi
    override fun frequency(): Int? = wifi.connectionInfo?.frequency
}

internal fun collectNetworkInfo(context: Context): JSONObject {
    val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return JSONObject()
    return NetworkInventoryCollector(AndroidNetworkInventorySource(wifi)).collect()
}

internal class NetworkInventoryCollector(private val source: NetworkInventorySource) {
    fun collect(): JSONObject = JSONObject().apply {
        put("wifi_enabled", source.wifiEnabled())
        put("wifi_connected", source.networkId() != null)
        put("wifi_ssid", source.ssid()?.removeSurrounding("\"") ?: "")
        put("wifi_ip", source.ipAddress()?.let { intToIp(it) } ?: "")
        put("wifi_link_speed", source.linkSpeed() ?: 0)
        put("wifi_rssi", source.rssi() ?: 0)
        put("wifi_frequency", source.frequency() ?: 0)
    }

    private fun intToIp(ip: Int): String {
        return "${ip and 0xFF}.${ip shr 8 and 0xFF}.${ip shr 16 and 0xFF}.${ip shr 24 and 0xFF}"
    }
}
