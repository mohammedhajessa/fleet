package com.fleet.dpc.feature.heartbeat

import com.fleet.dpc.feature.heartbeat.HeartbeatRecovery
import com.fleet.dpc.feature.heartbeat.NetworkRecoveryGate
import kotlin.random.Random
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatRecoveryTest {
    @Test
    fun automaticHeartbeatRetriesStayInsideTheThreeMinuteLivenessWindow() {
        repeat(200) { failures ->
            val delay = HeartbeatRecovery.retryMillis(failures, Random.nextDouble())
            assertTrue("attempt $failures must never zero-spin", delay >= 1_000L)
            assertTrue("attempt $failures must stay inside 180s", delay <= 30_000L)
        }
        assertTrue(HeartbeatRecovery.retryMillis(0, 0.0) >= 1_000L)
        assertTrue(HeartbeatRecovery.retryMillis(64, 1.0) <= 30_000L)
    }

    @Test
    fun startupStaysJitteredInsteadOfCreatingAFleetWideRequestBurst() {
        repeat(600) {
            val initial = HeartbeatRecovery.initialMillis(Random.nextDouble())
            assertTrue("initial delay must stay in 1s..5s", initial in 1_000L..5_000L)
        }
        assertTrue(HeartbeatRecovery.initialMillis(1.0) <= 5_000L)
    }

    @Test
    fun firstObservedNetworkIsStartupNotRecovery() {
        val gate = NetworkRecoveryGate()
        assertFalse("boot jitter must still apply on first connectivity", gate.validated("wifi", now = 10_000L))
        assertFalse("the same first network must not signal twice", gate.validated("wifi", now = 60_000L))
    }

    @Test
    fun aValidatedNetworkTransitionBreaksAnOldRetryDeadlineButRepeatsDoNotSpam() {
        val gate = NetworkRecoveryGate()
        gate.validated("wifi", now = 0L)
        gate.lost("wifi")
        assertTrue("an actual recovery should cut the old wait", gate.validated("cell", now = 40_000L))
        assertFalse("the same recovered network must not signal twice", gate.validated("cell", now = 41_000L))
        gate.lost("cell")
        assertFalse(
            "flapping inside 30 seconds must not become a request storm",
            gate.validated("wifi", now = 45_000L),
        )
        gate.lost("wifi")
        assertTrue(gate.validated("cell", now = 80_000L))
    }
}
