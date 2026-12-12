package com.fleet.dpc.feature.inventory

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import java.net.InetAddress
import java.net.NetworkInterface
import org.json.JSONObject

/** Local platform reads only: no DNS query, external IP service or account enumeration. */
internal fun collectNetworkIdentity(context: Context, dpm: DevicePolicyManager, admin: ComponentName): JSONObject {
    val links = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        cm?.activeNetwork?.let { cm.getLinkProperties(it) }
    } catch (_: Exception) { null }
    val ownerMac = try {
        if (dpm.isDeviceOwnerApp(admin.packageName)) dpm.getWifiMacAddress(admin) else null
    } catch (_: Exception) { null }
    val interfaceMac = try {
        links?.interfaceName?.let { NetworkInterface.getByName(it)?.hardwareAddress }
            ?.joinToString(":") { "%02x".format(it.toInt() and 0xff) }
    } catch (_: Exception) { null }
    return NetworkIdentity.snapshot(links?.linkAddresses?.mapNotNull { it.address.hostAddress } ?: emptyList(),
        ownerMac, interfaceMac)
}

internal object NetworkIdentity {
    fun snapshot(addresses: List<String>, vararg macs: String?): JSONObject = JSONObject().apply {
        val usable = addresses.map { it.substringBefore('%') }.filter { text ->
            // Restrict to numeric literals before getByName, so it cannot resolve a hostname.
            if (!text.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) && !(text.contains(':') && text.matches(Regex("[0-9a-fA-F:]+")))) false
            else try {
                val ip = InetAddress.getByName(text)
                !ip.isAnyLocalAddress && !ip.isLoopbackAddress && !ip.isLinkLocalAddress && !ip.isMulticastAddress
            } catch (_: Exception) { false }
        }
        put("ip_address", usable.firstOrNull { !it.contains(':') } ?: usable.firstOrNull() ?: "")
        put("mac_address", macs.firstNotNullOfOrNull { mac ->
            mac?.lowercase()?.takeIf { value ->
                value.matches(Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")) &&
                    value !in setOf("00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff") &&
                    (value.substringBefore(':').toInt(16) and 1) == 0
            }
        } ?: "")
    }
}
