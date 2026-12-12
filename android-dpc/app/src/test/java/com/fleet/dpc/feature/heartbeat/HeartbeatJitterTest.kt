package com.fleet.dpc.feature.heartbeat

import com.fleet.dpc.feature.heartbeat.MAX_HEARTBEAT_JITTER
import com.fleet.dpc.feature.heartbeat.jitteredDelayMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wait between heartbeat cycles, and whether it still spreads a fleet out.
 *
 * A batch configuration update is what makes this matter: hundreds of devices
 * apply the same update on their own heartbeats, and every one of them then waits
 * the identical two seconds, so the newly configured server receives the whole
 * fleet at once. The spread that prevents it is one line, and it is the kind of
 * line that gets "simplified" away by someone who reads it as noise.
 */
class HeartbeatJitterTest {

    @Test
    fun `a wait is never shortened`() {
        // Reporting sooner than the server asked is what turns a fleet into a
        // flood, so the jitter is only ever additive. This is the property that
        // matters most and the one a sign error would break.
        for (jitter in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            assertTrue(
                "jitter $jitter shortened a 15s wait",
                jitteredDelayMillis(15, jitter) >= 15_000L,
            )
        }
    }

    @Test
    fun `the jittered wait stays inside the documented bound`() {
        val base = 15_000L
        val ceiling = base + (base * MAX_HEARTBEAT_JITTER).toLong()
        assertEquals(base, jitteredDelayMillis(15, 0.0))
        assertEquals(ceiling, jitteredDelayMillis(15, 1.0))
        assertTrue(jitteredDelayMillis(15, 0.5) in base until ceiling)
    }

    @Test
    fun `a two second drain still gets a usable spread`() {
        // A fifth of two seconds rounds to zero in whole seconds, which would
        // leave the post-update herd exactly as synchronised as before. The floor
        // exists for this case, and it is the case that matters: the drain is the
        // wait that follows a device applying a configuration update.
        val base = 2_000L
        val widest = jitteredDelayMillis(2, 1.0)
        assertTrue(
            "a 2s drain must spread by at least a second, got ${widest - base}ms",
            widest - base >= 1_000L,
        )
    }

    @Test
    fun `an out of range jitter cannot escape the bound`() {
        // Defensive: the caller draws from Random.nextDouble(), which is already
        // in range, but a clamped input means a future caller cannot widen the
        // window by accident.
        assertEquals(15_000L, jitteredDelayMillis(15, -3.0))
        assertEquals(jitteredDelayMillis(15, 1.0), jitteredDelayMillis(15, 9.0))
    }

    @Test
    fun `a non positive interval does not become a busy loop`() {
        // Zero must stay zero rather than picking up the floor, or a
        // misconfigured interval would sleep for a second instead of never.
        assertEquals(0L, jitteredDelayMillis(0, 1.0))
        assertEquals(0L, jitteredDelayMillis(-5, 1.0))
    }
}
