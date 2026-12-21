package com.fleet.dpc.feature.heartbeat

/** Wake lease retry timing and the independent HTTPS reconciliation deadline. */
internal object WakeTiming {
    fun initialMillis(random: Double): Long = (60_000 * random.coerceIn(0.0, 1.0)).toLong()
    fun heartbeatMillis(random: Double): Long = jitteredDelayMillis(60, random)
    // An immediate work fetch does not move a future periodic deadline.
    fun nextPeriodicMillis(deadline: Long, now: Long, random: Double): Long =
        if (now < deadline) deadline else now + heartbeatMillis(random)
    // Equal jitter: a nonzero floor prevents random samples of zero from spinning.
    fun retryMillis(failures: Int, random: Double): Long {
        val cap = minOf(300_000L, 2_000L * (1L shl failures.coerceIn(0, 8)))
        return cap / 2 + (cap / 2 * random.coerceIn(0.0, 1.0)).toLong()
    }
}

/** A missing socket is not evidence of pending work. Preserve the periodic
 * phase across socket transitions and cap additional post-work drains. */
internal class HeartbeatCadence(start: Long, random: Double) {
    private var periodic = start + WakeTiming.initialMillis(random)
    private var drain = Long.MAX_VALUE
    private var drainsLeft = 0

    val due: Long get() = minOf(periodic, drain)

    fun succeeded(now: Long, didWork: Boolean, periodSample: Double, drainSample: Double) {
        if (now >= periodic) {
            periodic = WakeTiming.nextPeriodicMillis(periodic, now, periodSample)
            drainsLeft = 2
        }
        drain = Long.MAX_VALUE
        if (didWork && drainsLeft > 0) {
            drainsLeft--
            drain = now + jitteredDelayMillis(2, drainSample)
        }
    }
}

internal const val MAX_HEARTBEAT_JITTER = 0.2

internal fun jitteredDelayMillis(baseSeconds: Long, jitter: Double): Long {
    if (baseSeconds <= 0L) return 0L
    val base = baseSeconds * 1000L
    val spread = maxOf((base * MAX_HEARTBEAT_JITTER).toLong(), 1_000L)
    return base + (spread * jitter.coerceIn(0.0, 1.0)).toLong()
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
