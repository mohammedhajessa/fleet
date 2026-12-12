package com.fleet.dpc.feature.monitoring

import com.fleet.dpc.feature.monitoring.HeartbeatLink
import com.fleet.dpc.feature.monitoring.heartbeatLink
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The DPC can only present an accurate enrollment screen if it stops assuming the
 * stored state is current.
 *
 * These tests pin the rule that replaced "ask the server whether we are still
 * enrolled", which failed in the worst possible way: a device the server had
 * deleted kept showing "connected", so there was no enrollment form to re-enroll
 * from, and no indication anything was wrong.
 */
class HeartbeatLinkTest {

    private val now = 1_700_000_000_000L

    private fun at(millisAgo: Long) = heartbeatLink(now, now - millisAgo, intervalSeconds = 15)

    @Test
    fun `a device that just reported is fresh`() {
        assertEquals(HeartbeatLink.FRESH, at(0))
        assertEquals(HeartbeatLink.FRESH, at(5_000))
    }

    /** One or two dropped cycles is routine and must not un-enroll a working device. */
    @Test
    fun `a few missed cycles are tolerated`() {
        assertEquals(HeartbeatLink.FRESH, at(15_000))
        assertEquals(HeartbeatLink.FRESH, at(45_000))
        assertEquals(HeartbeatLink.FRESH, at(90_000))
    }

    /**
     * The case that actually bit: enrolled, but the loop is dead.
     *
     * It must be reported as silent so the enrollment form comes back, rather than
     * continuing to claim a connection that does not exist.
     */
    @Test
    fun `a device that stopped reporting is silent`() {
        assertEquals(HeartbeatLink.SILENT, at(10 * 60_000))
        assertEquals(HeartbeatLink.SILENT, at(6 * 60 * 60_000))
    }

    /** Enrolled but never heard from: the loop was never armed, or died at enrollment. */
    @Test
    fun `an enrolled device that never reported is not trusted`() {
        assertEquals(HeartbeatLink.NEVER_REPORTED, heartbeatLink(now, 0L, 15))
        assertEquals(HeartbeatLink.NEVER_REPORTED, heartbeatLink(now, -1L, 15))
    }

    /**
     * The tolerance scales with the configured interval.
     *
     * A device on a long interval would otherwise be declared silent between
     * perfectly healthy beats.
     */
    @Test
    fun `tolerance scales with the heartbeat interval`() {
        // 900s interval, last report 10 minutes ago: nothing like overdue.
        assertEquals(HeartbeatLink.FRESH, heartbeatLink(now, now - 10 * 60_000, 900))
        // Same gap on a 15s interval: long overdue.
        assertEquals(HeartbeatLink.SILENT, heartbeatLink(now, now - 10 * 60_000, 15))
    }

    /** A zero or negative interval must not produce a zero tolerance. */
    @Test
    fun `a nonsensical interval still tolerates ordinary jitter`() {
        assertEquals(HeartbeatLink.FRESH, heartbeatLink(now, now - 30_000, 0))
        assertEquals(HeartbeatLink.FRESH, heartbeatLink(now, now - 30_000, -5))
    }

    /**
     * A clock that jumped backwards must not read as an enormous silence.
     *
     * Otherwise an NTP correction on the tablet would silently un-enroll it.
     */
    @Test
    fun `a backwards clock is not treated as silence`() {
        val lastSuccess = now + 60_000
        assertEquals(HeartbeatLink.FRESH, heartbeatLink(now, lastSuccess, 15))
    }

    /** Exactly on the boundary is still trusted; only past it counts as silence. */
    @Test
    fun `the boundary is inclusive of trust`() {
        val intervalSeconds = 15
        val tolerance = maxOf(intervalSeconds * 1000L * 6, 300_000L)
        assertEquals(HeartbeatLink.FRESH, heartbeatLink(now, now - tolerance, intervalSeconds))
        assertEquals(HeartbeatLink.SILENT, heartbeatLink(now, now - tolerance - 1, intervalSeconds))
    }

    /**
     * The regression, stated as a test.
     *
     * At a 15s interval this is 8 missed cycles. It was previously SILENT, and
     * SILENT meant the enrollment form: closing the app for two minutes was enough
     * to lose the management screen and be invited to re-enroll, which created a
     * new host each time and left the real one holding the device with commands
     * queued against it. Android defers idle alarms and freezes backgrounded apps
     * routinely, so a managed tablet reaches this state completely normally.
     *
     * A device being quiet must never on its own read as un-enrolled. Fleet saying
     * it does not know the device is the signal; this is only the absence of one.
     */
    @Test
    fun `two minutes of silence at a 15s interval is not treated as un-enrolled`() {
        assertEquals(HeartbeatLink.FRESH, heartbeatLink(now, now - 2 * 60_000, 15))
        assertEquals(HeartbeatLink.FRESH, heartbeatLink(now, now - 4 * 60_000, 15))
    }
}
