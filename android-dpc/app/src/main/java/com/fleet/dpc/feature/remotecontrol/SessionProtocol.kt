package com.fleet.dpc.feature.remotecontrol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wire protocol for remote session frames.
 *
 * Each frame is a binary WebSocket message: a 16-byte header followed by the
 * encoded image.
 *
 * ```
 *  off size field
 *    0   1   version        0x01
 *    1   1   codec          0x01 = WebP, 0x02 = JPEG
 *    2   1   flags          0x01 = placeholder (not screen content)
 *    3   1   reserved       0
 *    4   4   frame_id       uint32 BE, monotonic per session
 *    8   2   width          uint16 BE
 *   10   2   height         uint16 BE
 *   12   4  captured_at    uint32 BE, unix seconds
 *   16   …   encoded bytes
 * ```
 *
 * `captured_at` is in seconds, not milliseconds: a `uint32` of epoch
 * milliseconds would have overflowed in 1971.
 */
object SessionProtocol {

    const val PROTOCOL_VERSION: Byte = 0x01
    const val HEADER_SIZE = 16

    // Flags.
    const val FLAG_PLACEHOLDER: Byte = 0x01

    /**
     * Encodes a frame into a binary WebSocket message.
     */
    fun encodeFrame(frame: EncodedFrame): ByteArray {
        val buffer = ByteBuffer.allocate(HEADER_SIZE + frame.data.size).order(ByteOrder.BIG_ENDIAN)
        buffer.put(PROTOCOL_VERSION)
        buffer.put(frame.codec.byte)
        buffer.put(frame.flags)
        buffer.put(0) // reserved
        buffer.putInt(frame.frameId)
        buffer.putShort(frame.width.toShort())
        buffer.putShort(frame.height.toShort())
        buffer.putInt(frame.capturedAtUnixSeconds)
        buffer.put(frame.data)
        return buffer.array()
    }

    /**
     * Decodes a frame header from a binary message.
     *
     * Returns null when the message is too short or has an unsupported version.
     */
    fun decodeHeader(data: ByteArray): FrameHeader? {
        if (data.size < HEADER_SIZE) return null
        val buffer = ByteBuffer.wrap(data, 0, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        val version = buffer.get()
        if (version != PROTOCOL_VERSION) return null
        val codec = buffer.get()
        val flags = buffer.get()
        buffer.get() // reserved
        val frameId = buffer.getInt()
        val width = buffer.getShort().toInt() and 0xFFFF
        val height = buffer.getShort().toInt() and 0xFFFF
        val capturedAt = buffer.getInt()
        return FrameHeader(
            version = version,
            codec = codec,
            flags = flags,
            frameId = frameId,
            width = width,
            height = height,
            capturedAt = capturedAt,
        )
    }

    /**
     * A decoded frame header.
     */
    data class FrameHeader(
        val version: Byte,
        val codec: Byte,
        val flags: Byte,
        val frameId: Int,
        val width: Int,
        val height: Int,
        val capturedAt: Int,
    )

    /**
     * Creates a placeholder frame for secure windows.
     *
     * A placeholder frame has flags = FLAG_PLACEHOLDER and no image data.
     * The viewer shows a "screen unavailable" message instead of a stale frame.
     */
    fun createPlaceholderFrame(frameId: Int): EncodedFrame {
        return EncodedFrame(
            frameId = frameId,
            width = 0,
            height = 0,
            capturedAtUnixSeconds = (System.currentTimeMillis() / 1000).toInt(),
            codec = EncodedFrame.Codec.WEBP,
            flags = FLAG_PLACEHOLDER,
            data = ByteArray(0),
        )
    }
}
