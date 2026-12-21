package com.fleet.dpc.feature.heartbeat

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatCadenceTest {
    @Test fun repeatedWorkCannotKeepTheFastTimerAlive() {
        val schedule = HeartbeatCadence(1_000, 0.0)
        assertEquals(1_000L, schedule.due)
        schedule.succeeded(1_000, true, 0.0, 0.0)
        assertEquals(3_000L, schedule.due)
        schedule.succeeded(3_000, true, 0.0, 1.0)
        assertEquals(6_000L, schedule.due)
        schedule.succeeded(6_000, true, 1.0, 0.0)
        assertEquals(61_000L, schedule.due)
    }

    @Test fun idleResultEndsDrainAndEarlyWakePreservesPhase() {
        val schedule = HeartbeatCadence(5_000, 0.0)
        schedule.succeeded(5_000, false, 1.0, 1.0)
        schedule.succeeded(20_000, true, 0.0, 0.5)
        assertEquals(22_500L, schedule.due)
        schedule.succeeded(22_500, false, 0.0, 0.0)
        assertEquals(77_000L, schedule.due)
    }

    @Test fun idleFallbackRemainsBoundedAcrossFleetSizes() {
        for (size in listOf(600, 1_000, 5_000)) {
            val random = Random(size)
            val buckets = IntArray(1_800)
            repeat(size) {
                val schedule = HeartbeatCadence(0, random.nextDouble())
                while (schedule.due < 1_800_000L) {
                    val now = schedule.due
                    buckets[(now / 1000).toInt()]++
                    schedule.succeeded(now, false, random.nextDouble(), random.nextDouble())
                    assertTrue(schedule.due - now in 60_000L..72_000L)
                }
            }
            val idle = buckets.drop(120)
            assertTrue(idle.average() in size / 72.0..size / 60.0)
            val peakStartup = buckets.take(60).max()
            assertTrue(peakStartup < size / 15)
            println("Timing model only: devices=$size idleRps=${idle.average()} peakStartup=$peakStartup")
        }
    }
}
