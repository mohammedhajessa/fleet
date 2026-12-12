package com.fleet.dpc.feature.remotecontrol

import com.fleet.dpc.feature.remotecontrol.EncodedFrame
import com.fleet.dpc.feature.remotecontrol.FramePump
import com.fleet.dpc.feature.remotecontrol.FrameSlot
import com.fleet.dpc.feature.remotecontrol.SessionProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pump is the handoff between the capture pipeline and the socket, and
 * every way that handoff can go wrong is invisible when it does:
 *
 * - never taking from the slot (or taking only after the send) silently caps
 *   the viewer at a fraction of the capture rate, or at nothing at all;
 * - advancing the stale-click baseline for a frame that never left the device
 *   rejects fresh clicks as stale;
 * - letting a send failure kill the loop reproduces the original defect --
 *   frames captured forever, zero fps, healthy-looking logs.
 *
 * So the tests pin the protocol: take atomically first, send second, report
 * the id only on success, and idle rather than drain while disconnected.
 */
class FramePumpTest {

    private fun frame(id: Int) = EncodedFrame(
        frameId = id,
        width = 1080,
        height = 1920,
        capturedAtUnixSeconds = 1_700_000_000,
        codec = EncodedFrame.Codec.WEBP,
        flags = 0,
        data = byteArrayOf(1, 2, 3),
    )

    @Test
    fun `sent frame reaches the wire and its id becomes the reported baseline`() {
        val slot = FrameSlot<EncodedFrame>()
        slot.swap(frame(42))

        var sent: ByteArray? = null
        var reported: Int? = null
        var dropped: Int? = null
        val pump = FramePump(
            frames = slot,
            isRunning = { true },
            isConnected = { true },
            send = { bytes -> sent = bytes; true },
            onSent = { reported = it },
            onDropped = { dropped = it },
        )

        assertEquals(FramePump.Outcome.SENT, pump.pumpOnce())

        val bytes = requireNotNull(sent) { "the pump must have written a frame" }
        val header = requireNotNull(SessionProtocol.decodeHeader(bytes))
        assertEquals("the frame on the wire must carry the captured frame id", 42, header.frameId)
        assertEquals("a sent frame must advance the stale-click baseline", 42, reported)
        assertNull("a sent frame is not a dropped frame", dropped)
        assertFalse("the take must empty the slot so the next frame can land", slot.isOccupied())
    }

    @Test
    fun `a frame published during the send survives for the next pass`() {
        val slot = FrameSlot<EncodedFrame>()
        slot.swap(frame(7))

        val sentIds = mutableListOf<Int>()
        var injectNext = true
        val pump = FramePump(
            frames = slot,
            isRunning = { true },
            isConnected = { true },
            send = { bytes ->
                sentIds.add(requireNotNull(SessionProtocol.decodeHeader(bytes)).frameId)
                if (injectNext) {
                    injectNext = false
                    // The capture loop publishes while this send is in flight.
                    slot.swap(frame(8))
                }
                true
            },
            onSent = {},
        )

        assertEquals(FramePump.Outcome.SENT, pump.pumpOnce())
        assertTrue(
            "a frame published during the send must wait in the slot, " +
                "not be cleared out from under the sender",
            slot.isOccupied()
        )

        assertEquals(FramePump.Outcome.SENT, pump.pumpOnce())
        assertEquals("both frames must go out, in order", listOf(7, 8), sentIds)
    }

    @Test
    fun `nothing is taken while the transport is disconnected`() {
        val slot = FrameSlot<EncodedFrame>()
        slot.swap(frame(3))

        var sendCalls = 0
        val pump = FramePump(
            frames = slot,
            isRunning = { true },
            isConnected = { false },
            send = { sendCalls++; true },
            onSent = {},
        )

        assertEquals(FramePump.Outcome.IDLE, pump.pumpOnce())
        assertEquals("a disconnected pump must not attempt a send", 0, sendCalls)
        assertTrue(
            "the newest frame must still be waiting for reconnect",
            slot.isOccupied()
        )
    }

    @Test
    fun `an empty slot is idle, not a send`() {
        var sendCalls = 0
        val pump = FramePump(
            frames = FrameSlot(),
            isRunning = { true },
            isConnected = { true },
            send = { sendCalls++; true },
            onSent = {},
        )

        assertEquals(FramePump.Outcome.IDLE, pump.pumpOnce())
        assertEquals("an empty slot must not produce a write", 0, sendCalls)
    }

    @Test
    fun `a failed send drops the frame and does not advance the baseline`() {
        val slot = FrameSlot<EncodedFrame>()
        slot.swap(frame(5))

        var reported: Int? = null
        var dropped: Int? = null
        val pump = FramePump(
            frames = slot,
            isRunning = { true },
            isConnected = { true },
            send = { false },
            onSent = { reported = it },
            onDropped = { dropped = it },
        )

        assertEquals(FramePump.Outcome.DROPPED, pump.pumpOnce())
        assertNull(
            "a frame the viewer never saw must not become the stale-click " +
                "baseline -- it would reject clicks on frames that arrived later",
            reported
        )
        assertEquals("the drop must be reported for diagnostics", 5, dropped)
        assertFalse("a failed frame must not be resent from the slot", slot.isOccupied())
    }

    @Test
    fun `a throwing transport is contained to one frame`() {
        val slot = FrameSlot<EncodedFrame>()
        slot.swap(frame(9))

        var reported: Int? = null
        var error: Exception? = null
        val pump = FramePump(
            frames = slot,
            isRunning = { true },
            isConnected = { true },
            send = { throw IllegalStateException("socket closed") },
            onSent = { reported = it },
            onError = { error = it },
        )

        assertEquals(FramePump.Outcome.DROPPED, pump.pumpOnce())
        assertNotNull("the failure must surface for logging, not vanish", error)
        assertNull("a frame that threw must not advance the baseline", reported)
        assertFalse(slot.isOccupied())
    }

    @Test
    fun `the loop sleeps when idle and exits when the session stops`() {
        var running = true
        var sleeps = 0
        val pump = FramePump(
            frames = FrameSlot(),
            isRunning = { running },
            isConnected = { false },
            send = { throw AssertionError("an idle pump must not send") },
            onSent = {},
            sleep = {
                sleeps++
                running = false
                // Anti-hang guard: if run() ever stops consulting isRunning,
                // fail loudly instead of wedging the suite.
                if (sleeps > 10) throw AssertionError("run() did not stop")
            },
        )

        pump.run(20)
        assertEquals("an idle pass must wait rather than spin", 1, sleeps)
    }
}
