package com.fleet.dpc

import com.fleet.dpc.feature.remotecontrol.EncodedFrame
import com.fleet.dpc.feature.remotecontrol.SessionProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Byte-for-byte device-to-gateway video contract (not a live WebSocket test). */
class RemoteSessionWireContractTest {
    @Test
    fun frameHeaderIsSixteenBytesInNetworkByteOrderFollowedByTheUnchangedImage() {
        val image = byteArrayOf(0x7f, 0, 0x42)
        val bytes = SessionProtocol.encodeFrame(EncodedFrame(
            frameId = 0x01020304, width = 1080, height = 1920,
            capturedAtUnixSeconds = 0x0a0b0c0d,
            codec = EncodedFrame.Codec.JPEG, flags = 0, data = image,
        ))
        assertArrayEquals(byteArrayOf(
            1, 2, 0, 0, 1, 2, 3, 4,
            4, 56, 7, -128, 10, 11, 12, 13,
            0x7f, 0, 0x42,
        ), bytes)
        assertEquals(16 + image.size, bytes.size)
        val header = SessionProtocol.decodeHeader(bytes)!!
        assertEquals(0x01020304, header.frameId)
        assertEquals(1080, header.width)
        assertEquals(1920, header.height)
        assertEquals(0x0a0b0c0d, header.capturedAt)
        assertEquals(EncodedFrame.Codec.JPEG.byte, header.codec)
        assertArrayEquals(image, bytes.copyOfRange(16, bytes.size))
    }

    @Test
    fun incompleteOrUnknownVersionFrameIsIgnoredAndPlaceholderContainsNoScreenData() {
        assertNull(SessionProtocol.decodeHeader(ByteArray(15)))
        assertNull(SessionProtocol.decodeHeader(ByteArray(16).apply { this[0] = 2 }))
        val placeholder = SessionProtocol.encodeFrame(SessionProtocol.createPlaceholderFrame(7))
        assertEquals(16, placeholder.size)
        assertEquals(7, SessionProtocol.decodeHeader(placeholder)!!.frameId)
        assertEquals(SessionProtocol.FLAG_PLACEHOLDER, SessionProtocol.decodeHeader(placeholder)!!.flags)
        assertTrue(placeholder.copyOfRange(16, placeholder.size).isEmpty())
    }
}
