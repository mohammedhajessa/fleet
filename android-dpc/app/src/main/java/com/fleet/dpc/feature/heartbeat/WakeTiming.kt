package com.fleet.dpc.feature.heartbeat

/** Pure timing functions, shared by reconnect and HTTPS failure scheduling. */
internal object WakeTiming {
    fun initialMillis(random: Double): Long = (60_000 * random.coerceIn(0.0, 1.0)).toLong()
    fun heartbeatMillis(random: Double): Long = 60_000L + (12_000 * random.coerceIn(0.0, 1.0)).toLong()
    // An immediate work fetch does not move a future periodic deadline.
    fun nextPeriodicMillis(deadline: Long, now: Long, random: Double): Long =
        if (now < deadline) deadline else now + heartbeatMillis(random)
    // Equal jitter: a nonzero floor prevents random samples of zero from spinning.
    fun retryMillis(failures: Int, random: Double): Long {
        val cap = minOf(300_000L, 2_000L * (1L shl failures.coerceIn(0, 8)))
        return cap / 2 + (cap / 2 * random.coerceIn(0.0, 1.0)).toLong()
    }
}

/** One coalesced signal. Wake callbacks never execute commands on socket threads. */
internal object WakeSignals {
    private val lock = java.lang.Object()
    private var pending = false
    private var stateChanged = false
    private var networkRecovery = false
    fun request() = synchronized(lock) { pending = true; lock.notifyAll() }
    fun changed() = synchronized(lock) { stateChanged = true; lock.notifyAll() }
    fun networkRecovered() = synchronized(lock) { networkRecovery = true; stateChanged = true; lock.notifyAll() }
    fun takeNetworkRecovery(): Boolean = synchronized(lock) { val value = networkRecovery; networkRecovery = false; value }
    fun take(): Boolean = synchronized(lock) { val value = pending; pending = false; stateChanged = false; value }
    fun await(millis: Long) = synchronized(lock) { if (!pending && !stateChanged && millis > 0) lock.wait(millis) }
}
