package com.fleet.dpc.feature.heartbeat

import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WakeTimingTest {
    @Test fun wakeFetchesDoNotResynchronizePeriodicDeadlines() {
        val random = Random(600)
        val initial = (0 until 600).map { 10_000L + WakeTiming.initialMillis(random.nextDouble()) }
        val afterBroadcast = initial.map { WakeTiming.nextPeriodicMillis(it, 5_000, random.nextDouble()) }
        assertEquals(initial, afterBroadcast)
        assertEquals(132_000L, WakeTiming.nextPeriodicMillis(60_000, 60_000, 1.0))
    }
    @Test fun initialAndPeriodicBounds() {
        assertEquals(0L, WakeTiming.initialMillis(0.0))
        assertEquals(60_000L, WakeTiming.initialMillis(1.0))
        assertEquals(60_000L, WakeTiming.heartbeatMillis(0.0))
        assertEquals(72_000L, WakeTiming.heartbeatMillis(1.0))
    }
    @Test fun backoffIsExponentialBoundedAndNeverZero() {
        assertEquals(1_000L, WakeTiming.retryMillis(0, 0.0))
        assertEquals(2_000L, WakeTiming.retryMillis(1, 0.0))
        assertEquals(300_000L, WakeTiming.retryMillis(100, 1.0))
        repeat(100) { assertTrue(WakeTiming.retryMillis(it, 0.0) in 1_000..300_000) }
    }
    @Test fun sixHundredInitialPollsAndReconnectsAreDistributed() {
        val random = Random(48)
        val buckets = IntArray(60)
        repeat(600) { buckets[(WakeTiming.initialMillis(random.nextDouble()) / 1000).toInt()]++ }
        assertTrue(buckets.all { it > 0 })
        assertTrue(buckets.max() < 25)
        val retries = (0 until 600).map { WakeTiming.retryMillis(5, random.nextDouble()) }.toSet()
        assertTrue(retries.size > 580)
    }
    @Test fun signalsCoalesceWithoutDroppingARequestBeforeWait() {
        WakeSignals.take()
        repeat(600) { WakeSignals.request() }
        WakeSignals.await(60_000)
        assertTrue(WakeSignals.take())
        assertFalse(WakeSignals.take())
    }
    @Test fun losingTheChannelDoesNotRequestASynchronizedFleetWidePoll() {
        WakeSignals.take()
        WakeSignals.changed()
        assertFalse(WakeSignals.take())
    }
    private fun complete() = JSONObject().put("hardware_info", JSONObject()).put("os_info", JSONObject())
        .put("app_inventory", JSONObject().put("apps", JSONArray()))
    private fun accepted() = JSONObject().put("inventory_reporting", JSONObject().put("version", 1)
        .put("baselines", JSONObject().apply { InventoryDeltaReporter.SECTIONS.forEach { put(it, "a".repeat(64)) } }))
    @Test fun phasedInventoryKeepsItsPhaseAfterCommandFullSnapshots() {
        val reporter = InventoryDeltaReporter(fullIntervalMs = 900_000, initialPhase = 0.5)
        reporter.acknowledge(reporter.prepare("s", complete(), 0), accepted(), 0)
        assertFalse(reporter.prepare("s", complete(), 300_000).full)
        reporter.forceNextFull()
        reporter.acknowledge(reporter.prepare("s", complete(), 400_000), accepted(), 400_000)
        assertTrue(reporter.prepare("s", complete(), 450_000).full)
        reporter.acknowledge(reporter.prepare("s", complete(), 450_000), accepted(), 450_000)
        assertFalse(reporter.prepare("s", complete(), 1_000_000).full)
        assertTrue(reporter.prepare("s", complete(), 1_350_000).full)
    }
    @Test fun coldStartDoesNotBypassStaggerButChangesAreDetectedAfterAcknowledgement() {
        val reporter = InventoryDeltaReporter()
        assertFalse(reporter.hasChanges(complete()))
        reporter.acknowledge(reporter.prepare("s", complete(), 0), accepted(), 0)
        assertFalse(reporter.hasChanges(complete()))
        val changed = complete().put("hardware_info", JSONObject().put("name", "changed"))
        assertTrue(reporter.hasChanges(changed))
    }
    @Test fun sixHundredFullRefreshesArePhasedAcrossTheQuarterHour() {
        val random = Random(15)
        val buckets = IntArray(15)
        repeat(600) {
            val phase = random.nextDouble()
            val reporter = InventoryDeltaReporter(initialPhase = phase)
            reporter.acknowledge(reporter.prepare("s", complete(), 0), accepted(), 0)
            val due = (900_000 * phase).toLong()
            if (due > 0) assertFalse(reporter.prepare("s", complete(), due - 1).full)
            assertTrue(reporter.prepare("s", complete(), due).full)
            buckets[(due / 60_000).toInt()]++
        }
        assertTrue(buckets.all { it in 20..65 })
    }
}
