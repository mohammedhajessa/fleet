package com.fleet.dpc.feature.remotecontrol

import com.fleet.dpc.feature.remotecontrol.CaptureWake
import com.fleet.dpc.feature.remotecontrol.DelayedCaptureWake
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wake-up signal that lets an input event cut the capture loop's pacing
 * wait short.
 *
 * Two behaviours are load-bearing and both were wrong in the version that had to
 * be rolled back: a request must never be lost between one capture finishing and
 * the loop reaching its wait, and repeated requests must not turn into repeated
 * extra captures. These pin both.
 */
class CaptureWakeTest {

    @Test
    fun `times out and reports no request when nothing happens`() {
        val wake = CaptureWake()
        val started = System.nanoTime()
        val woke = wake.await(50)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertFalse("must report that it timed out, not a request", woke)
        assertTrue("must actually wait the interval, took ${elapsedMs}ms", elapsedMs >= 40)
    }

    @Test
    fun `a request made before the wait is not lost`() {
        // The gap this covers is the real one: the loop finishes a capture, and
        // the input arrives before it reaches the wait. A signal that were only
        // checked after sleeping would be missed here, and the operator would
        // wait out the whole interval for a change that had already happened.
        val wake = CaptureWake()
        wake.request()

        val started = System.nanoTime()
        val woke = wake.await(5000)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("a request already pending must be consumed immediately", woke)
        assertTrue("must not have waited the interval, took ${elapsedMs}ms", elapsedMs < 500)
    }

    @Test
    fun `a request arriving during the wait wakes it early`() {
        val wake = CaptureWake()
        val waiter = Thread {
            Thread.sleep(50)
            wake.request()
        }
        waiter.start()

        val started = System.nanoTime()
        val woke = wake.await(5000)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        waiter.join()

        assertTrue("the in-flight request must wake the wait", woke)
        assertTrue("must not have waited the full interval, took ${elapsedMs}ms", elapsedMs < 1000)
    }

    @Test
    fun `a request is consumed exactly once`() {
        val wake = CaptureWake()
        wake.request()
        assertTrue("first wait consumes it", wake.await(10))
        assertFalse("and it is not seen twice", wake.await(10))
    }

    @Test
    fun `repeated requests collapse into one wake`() {
        // A drag or a held key dispatches many events. The screen only settles
        // once, so extra captures would find nothing new; what must not happen is
        // one wake per event.
        val wake = CaptureWake()
        repeat(50) { wake.request() }

        var consumed = 0
        if (wake.await(10)) consumed++
        if (wake.await(10)) consumed++
        assertTrue("50 requests must not become 2 captures, got $consumed", consumed <= 1)
    }

    @Test
    fun `reset drops an outstanding request`() {
        // A request left over from before the loop restarted should not shorten
        // the first interval of the new run.
        val wake = CaptureWake()
        wake.request()
        wake.reset()
        assertFalse(wake.await(10))
    }

    @Test
    fun `concurrent requests never lose a wake or deadlock`() {
        val wake = CaptureWake()
        val woken = AtomicInteger(0)
        val threads = (1..8).map { i ->
            Thread {
                repeat(100) {
                    if (i % 2 == 0) wake.request() else if (wake.await(2)) woken.incrementAndGet()
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000) }

        assertTrue("every waiter must have returned", threads.none { it.isAlive })
        assertTrue("wake-ups must have been observed", woken.get() > 0)
    }

    @Test
    fun `the delayed wake fires after the settle delay, not immediately`() {
        // The whole point of the delay: sampling the screen at the instant the
        // gesture is dispatched captures the pre-tap image, which the
        // fingerprint check then discards as unchanged. That is the defect that
        // got DPC 1.0.78 rolled back.
        val wake = CaptureWake()
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val delayed = DelayedCaptureWake(wake, scheduler)
            val started = System.nanoTime()
            delayed.requestAfter(160)

            assertFalse(
                "must not be signalled at dispatch time",
                wake.await(60),
            )
            val woke = wake.await(2000)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000

            assertTrue("the delayed request must eventually fire", woke)
            assertTrue("and not before the settle delay, took ${elapsedMs}ms", elapsedMs >= 140)
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `repeated delayed requests schedule one wake`() {
        val wake = CaptureWake()
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val delayed = DelayedCaptureWake(wake, scheduler)
            repeat(40) { delayed.requestAfter(120) }

            // Well past one delay: only one capture should have been requested.
            Thread.sleep(400)
            assertTrue(wake.await(50))
            assertFalse("a burst must not produce a second capture", wake.await(50))
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `a delayed request after shutdown does not throw`() {
        val wake = CaptureWake()
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val delayed = DelayedCaptureWake(wake, scheduler)
        scheduler.shutdownNow()

        // Stopping the loop shuts the scheduler down; an input event racing that
        // must be dropped quietly rather than taking the session down.
        delayed.requestAfter(50)
        assertFalse(wake.await(50))
    }

    @Test
    fun `interrupting a wait returns promptly and keeps the interrupt flag`() {
        val wake = CaptureWake()
        var interrupted = false
        val waiter = Thread {
            wake.await(5000)
            interrupted = Thread.currentThread().isInterrupted
        }
        waiter.start()
        Thread.sleep(50)
        waiter.interrupt()
        waiter.join(2000)

        assertFalse("an interrupted wait must not hang", waiter.isAlive)
        assertTrue("the interrupt must be preserved for the caller", interrupted)
    }

    @Test
    fun `a delayed wake still works when the scheduler has queued work`() {
        val wake = CaptureWake()
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val delayed = DelayedCaptureWake(wake, scheduler)
            scheduler.schedule({ /* unrelated queued work */ }, 10, TimeUnit.MILLISECONDS)
            delayed.requestAfter(30)
            assertTrue(wake.await(2000))
        } finally {
            scheduler.shutdownNow()
        }
    }
}
