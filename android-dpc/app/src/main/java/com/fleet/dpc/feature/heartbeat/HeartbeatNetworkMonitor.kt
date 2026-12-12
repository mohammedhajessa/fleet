package com.fleet.dpc.feature.heartbeat

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log

/** Owned by the reporting service, never by the Activity. No new permission or component. */
internal class HeartbeatNetworkMonitor(context: Context) {
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val gate = NetworkRecoveryGate()
    private var registered = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
            if (gate.validated(network, SystemClock.elapsedRealtime())) {
                Log.i("FleetDpc", "validated network recovered; scheduling reporting retry")
                WakeSignals.networkRecovered()
            }
        }
        override fun onLost(network: Network) { gate.lost(network) }
    }

    fun start() {
        if (registered) return
        try {
            manager?.registerDefaultNetworkCallback(callback)
            registered = manager != null
        } catch (error: Exception) {
            Log.w("FleetDpc", "network recovery monitoring unavailable (${error.javaClass.simpleName})")
        }
    }

    fun close() {
        if (registered) runCatching { manager?.unregisterNetworkCallback(callback) }
        registered = false
    }
}
