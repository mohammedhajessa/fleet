package com.fleet.dpc.feature.remotecontrol

import com.fleet.dpc.feature.remotecontrol.FrameChangeGate
import com.fleet.dpc.feature.remotecontrol.FrameFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whether a captured frame is worth sending.
 *
 * The bug this locks down: the capture loop decided "this screen is new", then
 * recorded it, and only afterwards encoded. When the encode failed the
 * placeholder went out but the screen had still been marked as seen -- so every
 * subsequent capture of that same unchanged screen was discarded as a duplicate,
 * and nothing was sent until the screen content changed.
 *
 * That is exactly the reported symptom: a live session showing "Still no screen
 * from the device" on an unlocked, perfectly capturable device, where the picture
 * appeared the instant Home, Back or Recents was pressed. Nothing about capture
 * was broken; the gate was suppressing a frame it had never actually sent.
 *
 * These exercise [FrameChangeGate] itself. An earlier test in this project
 * re-implemented the rule and so passed even with production code deliberately
 * broken, which is why the logic lives in its own class.
 */
class FrameChangeGateTest {

    private fun fp(vararg cells: Int) = intArrayOf(*cells)

    @Test
    fun `the first frame is always sent`() {
        val gate = FrameChangeGate()
        assertTrue(gate.shouldSend(fp(1, 2, 3)))
    }

    @Test
    fun `an unchanged screen is not sent twice`() {
        val gate = FrameChangeGate()
        val screen = fp(1, 2, 3)
        assertTrue(gate.shouldSend(screen))
        gate.markSent(screen)
        assertFalse("the same screen must not be sent again", gate.shouldSend(screen))
    }

    @Test
    fun `a changed screen is sent`() {
        val gate = FrameChangeGate()
        gate.markSent(fp(1, 2, 3))
        assertTrue(gate.shouldSend(fp(1, 2, 4)))
    }

    @Test
    fun `a screen that failed to encode is retried, not suppressed`() {
        // The regression, stated directly. The encode failed, so nothing was
        // sent; the next capture of the same screen must still be sent. With the
        // order inverted, this is where the session went permanently blank.
        val gate = FrameChangeGate()
        val screen = fp(7, 7, 7)

        // shouldSend said yes, but the encode failed and markSent was NOT called.
        assertTrue(gate.shouldSend(screen))

        // The device retries the same screen.
        assertTrue(
            "a screen that was never encoded must be retried, not dropped as a duplicate",
            gate.shouldSend(screen),
        )
    }

    @Test
    fun `repeated encode failures still leave the screen sendable`() {
        val gate = FrameChangeGate()
        val screen = fp(4, 5, 6)
        repeat(50) {
            assertTrue("attempt $it must still be willing to send", gate.shouldSend(screen))
        }
    }

    @Test
    fun `marking sent is what stops it, and only then`() {
        val gate = FrameChangeGate()
        val screen = fp(9, 9)
        assertTrue(gate.shouldSend(screen))
        gate.markSent(screen)
        assertFalse(gate.shouldSend(screen))
    }

    @Test
    fun `reset makes the current screen sendable again`() {
        // Used when the session state changes under the device, such as a
        // keyguard dismissal: the picture on the viewer is stale even if the
        // screen content matches.
        val gate = FrameChangeGate()
        val screen = fp(2, 2)
        gate.markSent(screen)
        assertFalse(gate.shouldSend(screen))
        gate.reset()
        assertTrue(gate.shouldSend(screen))
    }

    @Test
    fun `recovering after a failure sends exactly one frame`() {
        // The full sequence of the bug: repeated encode failures, then one
        // success, then an unchanged screen. Exactly one frame must reach the
        // viewer -- not zero, which was the reported symptom.
        val gate = FrameChangeGate()
        val screen = fp(11, 12, 13)

        // Models the capture loop: attempt if the gate allows, and only count a
        // frame as delivered when the encode succeeded and markSent ran.
        var delivered = 0
        repeat(3) {
            if (gate.shouldSend(screen)) {
                // encode fails: nothing delivered, markSent deliberately not called
            }
        }
        assertEquals("nothing is delivered while every encode fails", 0, delivered)

        if (gate.shouldSend(screen)) {
            delivered++
            gate.markSent(screen) // this encode worked
        }
        if (gate.shouldSend(screen)) {
            delivered++ // screen unchanged since: must not be sent again
        }

        assertEquals("exactly one frame should reach the viewer", 1, delivered)
    }

    @Test
    fun `a changed screen after a failure is still picked up`() {
        val gate = FrameChangeGate()
        val original = fp(1, 1, 1)
        assertTrue(gate.shouldSend(original)) // encode fails, nothing marked

        // The operator taps something, so the screen differs.
        val afterTap = fp(1, 1, 2)
        assertTrue(gate.shouldSend(afterTap))
        gate.markSent(afterTap)
        assertFalse(gate.shouldSend(afterTap))
    }
}
