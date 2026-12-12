package com.fleet.dpc.feature.monitoring

import org.junit.Assert.assertEquals
import org.junit.Test

class HeartbeatStatusPolicyTest {
    @Test
    fun `legacy entry point agrees with feature policy at status boundaries`() {
        val now = 1_700_000_000_000L
        val intervals = listOf(-5, 0, 5, 15, 900)
        val ages = listOf(-1L, 0L, 1L, 120_000L, 300_000L, 300_001L, 5_400_000L, 5_400_001L)
        for (interval in intervals) {
            for (age in ages) {
                val legacy = heartbeatLink(now, now - age, interval)
                val policy = HeartbeatStatusPolicy.evaluate(now, now - age, interval)
                assertEquals("interval=$interval, age=$age", legacy.name, policy.name)
            }
        }
        assertEquals(HeartbeatLink.NEVER_REPORTED, heartbeatLink(now, 0, 15))
        assertEquals(ReportingStatus.NEVER_REPORTED, HeartbeatStatusPolicy.evaluate(now, 0, 15))
    }
}
