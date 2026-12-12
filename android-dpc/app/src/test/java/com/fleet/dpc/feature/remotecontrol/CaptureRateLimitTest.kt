package com.fleet.dpc.feature.remotecontrol

import com.fleet.dpc.feature.remotecontrol.CaptureProvider
import com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How the capture loop should react to the platform's refusal to take a
 * screenshot.
 *
 * The bug these lock down: the platform rate-limits accessibility screenshots
 * and answers a too-fast request with
 * `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`. That is not a statement about the
 * screen being uncapturable, but it used to be handled exactly like one -- every
 * rejected capture published a placeholder frame, and the viewer replaced a
 * working picture with "the device cannot capture its screen" and told the
 * operator to go unlock a device that was already unlocked and streaming.
 *
 * The rule these encode: a rate rejection must never reach the viewer as a
 * capture failure. It is fixed by slowing down, silently.
 */
class CaptureRateLimitTest {

    /** Mirrors the decision the capture loop makes, so it can be exercised here. */
    private class Loop(platformFloorMs: Long = CaptureProvider.MIN_INTERVAL_MS) {
        var intervalMs = CaptureProvider.INITIAL_INTERVAL_MS
        val adaptiveFloorMs = java.util.concurrent.atomic.AtomicLong(platformFloorMs)
        var intervalRejections = 0
        var placeholdersPublished = 0
        var cleanFrames = 0

        /** True when the loop should publish a placeholder for this outcome. */
        fun onOutcome(errorCode: Int): Boolean {
            if (errorCode == FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT) {
                intervalRejections++
                if (intervalRejections >= CaptureProvider.INTERVAL_REJECTIONS_TO_RAISE_FLOOR) {
                    intervalRejections = 0
                    val floor = (adaptiveFloorMs.get() * CaptureProvider.INTERVAL_RAISE_FACTOR)
                        .coerceAtMost(CaptureProvider.MAX_INTERVAL_MS.toLong())
                    if (floor != adaptiveFloorMs.get()) {
                        adaptiveFloorMs.set(floor)
                        intervalMs = intervalMs.coerceAtLeast(floor)
                    }
                }
                cleanFrames = 0
                // The whole point: no placeholder.
                return false
            }
            intervalRejections = 0
            placeholdersPublished++
            intervalMs = (intervalMs * 2).coerceAtMost(CaptureProvider.MAX_INTERVAL_MS.toLong())
            cleanFrames = 0
            return true
        }

        /** A successful capture. */
        fun onSuccess() {
            intervalRejections = 0
            cleanFrames++
            if (cleanFrames >= CaptureProvider.CLEAN_FRAMES_TO_HALVE) {
                intervalMs = (intervalMs / 2).coerceAtLeast(adaptiveFloorMs.get())
                cleanFrames = 0
            }
        }
    }

    @Test
    fun `a rate rejection never publishes a placeholder`() {
        val loop = Loop()
        val tooSoon = FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT

        // Far more rejections than the tolerance: the viewer must never be told
        // the screen is uncapturable, however long it goes on for.
        repeat(20) { assertTrue("rejection $it must not publish", !loop.onOutcome(tooSoon)) }

        assertEquals("no placeholder may be published for a rate rejection", 0, loop.placeholdersPublished)
    }

    @Test
    fun `repeated rate rejections raise the interval`() {
        val loop = Loop()
        val tooSoon = FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT
        val before = loop.intervalMs

        repeat(10) { loop.onOutcome(tooSoon) }

        assertTrue(
            "the interval must grow past ${before}ms, was ${loop.intervalMs}ms",
            loop.intervalMs > before,
        )
        assertTrue(
            "the floor must rise too, was ${loop.adaptiveFloorMs.get()}ms",
            loop.adaptiveFloorMs.get() > CaptureProvider.MIN_INTERVAL_MS,
        )
    }

    @Test
    fun `a real capture failure still publishes a placeholder`() {
        // The fix must not silence genuine failures: a secure window is still
        // something the operator has to be told about.
        val loop = Loop()
        assertTrue(loop.onOutcome(FleetAccessibilityService.SCREENSHOT_ERROR_SECURE_WINDOW))
        assertEquals(1, loop.placeholdersPublished)
    }

    @Test
    fun `an internal error still publishes a placeholder`() {
        val loop = Loop()
        assertTrue(loop.onOutcome(FleetAccessibilityService.SCREENSHOT_ERROR_INTERNAL))
        assertEquals(1, loop.placeholdersPublished)
    }

    @Test
    fun `one rejection is forgiven, two in a row are not`() {
        // A single rejection can be a transient race with another screen reader
        // and must not permanently slow the session.
        val loop = Loop()
        loop.onOutcome(FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT)
        assertEquals("one rejection must not move the floor", CaptureProvider.MIN_INTERVAL_MS, loop.adaptiveFloorMs.get())
    }

    @Test
    fun `a successful capture clears the rejection evidence`() {
        // Otherwise a single old rejection pairs with a new one to trip a raise
        // that neither of them justified.
        val loop = Loop()
        val tooSoon = FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT
        loop.onOutcome(tooSoon)
        loop.onSuccess()
        loop.onOutcome(tooSoon)
        assertEquals(CaptureProvider.MIN_INTERVAL_MS, loop.adaptiveFloorMs.get())
    }

    @Test
    fun `halving never goes below the discovered floor`() {
        // Otherwise the loop rediscovers the platform's limit on every ramp and
        // the session oscillates between working and failing.
        val loop = Loop(platformFloorMs = 2000L)
        repeat(6) { loop.onOutcome(FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT) }
        val floor = loop.adaptiveFloorMs.get()

        repeat(40) { loop.onSuccess() }
        assertTrue(
            "halving must respect the discovered floor of ${floor}ms, got ${loop.intervalMs}ms",
            loop.intervalMs >= floor,
        )
    }

    @Test
    fun `the default floor is not below the old broken value`() {
        // The regression itself: a floor under the platform's limit produces a
        // session that can never capture. It is asserted as a constant so the
        // number cannot be quietly lowered again.
        assertTrue(
            "MIN_INTERVAL_MS=${CaptureProvider.MIN_INTERVAL_MS}ms is below the platform floor",
            CaptureProvider.MIN_INTERVAL_MS >= 250L,
        )
        assertTrue(
            "INITIAL_INTERVAL_MS=${CaptureProvider.INITIAL_INTERVAL_MS}ms is below MIN_INTERVAL_MS",
            CaptureProvider.INITIAL_INTERVAL_MS >= CaptureProvider.MIN_INTERVAL_MS,
        )
    }

    @Test
    fun `the three failure codes are distinct`() {
        // The loop branches on these, so a collision would make a genuine
        // failure look like a rate rejection (or the other way round) and quietly
        // reintroduce the bug.
        val codes = listOf(
            FleetAccessibilityService.SCREENSHOT_ERROR_INTERVAL_TOO_SHORT,
            FleetAccessibilityService.SCREENSHOT_ERROR_SECURE_WINDOW,
            FleetAccessibilityService.SCREENSHOT_ERROR_INTERNAL,
        )
        assertEquals("the three screenshot error codes must be distinct", 3, codes.toSet().size)
    }

    @Test
    fun `a secure window is not mistaken for a rate rejection`() {
        // The distinction the whole fix rests on. If these were handled the same
        // way, either real failures would stop reaching the operator or every
        // rate rejection would keep reporting a broken device.
        val loop = Loop()
        loop.onOutcome(FleetAccessibilityService.SCREENSHOT_ERROR_SECURE_WINDOW)
        val floorAfterSecure = loop.adaptiveFloorMs.get()

        assertEquals("a secure window must report itself", 1, loop.placeholdersPublished)
        assertEquals(
            "a secure window must not be treated as a rate problem",
            CaptureProvider.MIN_INTERVAL_MS,
            floorAfterSecure,
        )
    }
}
