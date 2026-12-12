package com.fleet.dpc.feature.heartbeat

/** Control-plane recovery stays well within Fleet's three-minute liveness window. */
internal object HeartbeatRecovery {
    fun initialMillis(random: Double): Long = 1_000L + (4_000 * random.coerceIn(0.0, 1.0)).toLong()
    fun retryMillis(failures: Int, random: Double): Long {
        val cap = minOf(30_000L, 2_000L * (1L shl failures.coerceIn(0, 8)))
        return cap / 2 + (cap / 2 * random.coerceIn(0.0, 1.0)).toLong()
    }
}

/** Only a transition to a validated default network may bypass an old retry deadline. */
internal class NetworkRecoveryGate {
    private var initialized = false
    private var current: Any? = null
    private var lastSignalAt: Long? = null

    @Synchronized fun validated(network: Any, now: Long): Boolean {
        if (current == network) return false
        current = network
        // Initial connectivity is not recovery; keep startup jitter for simultaneous boots.
        if (!initialized) { initialized = true; return false }
        val previous = lastSignalAt
        if (previous != null && now - previous < 30_000) return false
        lastSignalAt = now
        return true
    }

    @Synchronized fun lost(network: Any) {
        if (current == network) current = null
    }
}
