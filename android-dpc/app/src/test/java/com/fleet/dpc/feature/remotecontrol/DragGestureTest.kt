package com.fleet.dpc.feature.remotecontrol

import com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The drag path on the device is accumulated and replayed in one gesture, and
 * the movement stroke's duration is its whole pacing policy: too short and a
 * slow, careful drag reads as a flick; too long and a quick swipe crawls.
 * These tests pin the scaling to its bounds so a future edit cannot turn every
 * drag into a tap-length stroke (which would make a drag land as nothing, the
 * way the old single-point down/move/up dispatch did).
 */
class DragGestureTest {

    @Test
    fun `a nudge stays at the minimum duration`() {
        assertEquals(80L, FleetAccessibilityService.dragMovementMs(100f, 100f, 115f, 100f))
    }

    @Test
    fun `a full swipe replays in about half a second per thousand pixels`() {
        // 400px / 2px per ms = 200ms.
        assertEquals(200L, FleetAccessibilityService.dragMovementMs(0f, 0f, 400f, 0f))
    }

    @Test
    fun `a very long drag caps at the maximum`() {
        assertEquals(500L, FleetAccessibilityService.dragMovementMs(0f, 0f, 5000f, 0f))
    }

    @Test
    fun `an exactly-at-boundary drag is not clamped away`() {
        // 160px -> exactly 80ms; the coerce must keep the boundary, not shift it.
        assertEquals(80L, FleetAccessibilityService.dragMovementMs(0f, 0f, 160f, 0f))
    }

    @Test
    fun `the movement stroke measures euclidean distance, not per-axis`() {
        // 300px on each axis is ~424px of travel -> ~212ms.
        assertEquals(212L, FleetAccessibilityService.dragMovementMs(0f, 0f, 300f, 300f))
    }
}
