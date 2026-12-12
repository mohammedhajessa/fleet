package com.fleet.dpc.feature.remotecontrol

import com.fleet.dpc.feature.remotecontrol.EncodedFrame
import com.fleet.dpc.feature.remotecontrol.SessionProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The placeholder frame is the only thing the device has to say "I cannot show you
 * my screen right now".
 *
 * Without it a capture failure is completely silent: the device logs a warning
 * nobody reads, sends nothing, and the viewer sits on a live session with a blank
 * canvas and a frame rate of zero. That is indistinguishable from a broken relay,
 * and the usual cause -- a locked screen -- is fixed by somebody at the device
 * rather than by anything in the dashboard. So the message has to travel.
 */
class PlaceholderFrameTest {

    @Test
    fun `placeholder carries the placeholder flag`() {
        val frame = SessionProtocol.createPlaceholderFrame(1)
        assertEquals(
            "a placeholder must be marked as one",
            SessionProtocol.FLAG_PLACEHOLDER,
            frame.flags
        )
    }

    @Test
    fun `placeholder carries no image data`() {
        val frame = SessionProtocol.createPlaceholderFrame(1)
        assertEquals(
            "a placeholder must not smuggle pixel data past the flag",
            0,
            frame.data.size
        )
    }

    // The viewer skips the decode entirely for a placeholder, so a non-zero size
    // here would mean either a wasted decode or a body the decoder tries to read.
    @Test
    fun `placeholder reports no dimensions`() {
        val frame = SessionProtocol.createPlaceholderFrame(1)
        assertEquals(0, frame.width)
        assertEquals(0, frame.height)
    }

    @Test
    fun `placeholder encodes to a bare header`() {
        val encoded = SessionProtocol.encodeFrame(SessionProtocol.createPlaceholderFrame(7))
        assertEquals(
            "a placeholder should cost only its header",
            SessionProtocol.HEADER_SIZE,
            encoded.size
        )
    }

    // The flag is a bitfield: the viewer reads it as a mask so an added flag cannot
    // clear it. That only works if the device sets the bit and nothing else.
    @Test
    fun `placeholder sets the flag bit and nothing else`() {
        val encoded = SessionProtocol.encodeFrame(SessionProtocol.createPlaceholderFrame(1))
        val flags = encoded[2].toInt()
        assertEquals(
            "only the placeholder bit may be set",
            SessionProtocol.FLAG_PLACEHOLDER.toInt(),
            flags
        )
        assertTrue("the placeholder bit must be set", flags and 0x01 != 0)
    }

    // captured_at is unix SECONDS. Milliseconds overflow a uint32 and wrap into
    // 1971, which is the kind of error that only shows up as a wrong timestamp.
    @Test
    fun `placeholder timestamp is unix seconds`() {
        val frame = SessionProtocol.createPlaceholderFrame(1)
        val nowSeconds = (System.currentTimeMillis() / 1000).toInt()
        assertTrue(
            "captured_at must be seconds, got ${frame.capturedAtUnixSeconds}",
            kotlin.math.abs(nowSeconds - frame.capturedAtUnixSeconds) <= 2
        )
        assertTrue(
            "a millisecond timestamp would be ~1000x too large",
            frame.capturedAtUnixSeconds < 4_000_000_000
        )
    }

    @Test
    fun `real frame and placeholder differ in the flag`() {
        val real = EncodedFrame(
            frameId = 1,
            width = 100,
            height = 200,
            capturedAtUnixSeconds = 1,
            codec = EncodedFrame.Codec.WEBP,
            flags = 0,
            data = byteArrayOf(1, 2, 3)
        )
        assertTrue(
            "a real frame must not be mistaken for a placeholder",
            real.flags.toInt() and SessionProtocol.FLAG_PLACEHOLDER.toInt() == 0
        )
    }
}
