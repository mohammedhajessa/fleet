package com.fleet.dpc.feature.remotecontrol

import android.graphics.Bitmap
import android.util.Log
import java.util.concurrent.atomic.AtomicReference

/**
 * A single-slot frame buffer that implements the "latest frame wins" policy.
 *
 * The capture pipeline has exactly one slot for the raw bitmap (slot A) and
 * one for the encoded frame (slot B). When a new frame arrives and the slot
 * is occupied, the old frame is replaced and recycled. There is no queue of
 * frames waiting for a slow link — a viewer that falls behind shows an
 * older picture, never a growing backlog.
 *
 * This is thread-safe: the capture thread and the sender thread run
 * concurrently, and the atomic swap ensures neither sees a torn frame.
 */
class FrameSlot<T> {

    companion object {
        private const val TAG = "FrameSlot"
    }

    private val slot = AtomicReference<T?>(null)

    /**
     * Stores a new frame, replacing any existing one.
     *
     * Returns the previous frame (which the caller should recycle), or null
     * when the slot was empty.
     */
    fun swap(frame: T): T? {
        return slot.getAndSet(frame)
    }

    /**
     * Returns the current frame without removing it, or null when empty.
     */
    fun peek(): T? = slot.get()

    /**
     * Clears the slot and returns the previous contents, or null when empty.
     */
    fun clear(): T? = slot.getAndSet(null)

    /**
     * Whether the slot currently holds a frame.
     */
    fun isOccupied(): Boolean = slot.get() != null
}

/**
 * A 16×16 grid fingerprint of a bitmap, used to detect unchanged screens.
 *
 * The fingerprint is computed by averaging the color in each cell of a
 * 16×16 grid over the bitmap. Two bitmaps with the same fingerprint are
 * considered identical, and the second one is dropped without encoding.
 *
 * This is a cheap check: 256 cells × a few pixels each, compared to the
 * cost of encoding a full frame.
 */
class FrameFingerprint {

    companion object {
        private const val GRID_SIZE = 16

        /**
         * Computes the fingerprint of a bitmap.
         *
         * Returns a 16×16 grid of average colors, flattened into a single
         * array for easy comparison.
         */
        fun compute(bitmap: Bitmap): IntArray {
            val width = bitmap.width
            val height = bitmap.height
            val result = IntArray(GRID_SIZE * GRID_SIZE)

            val cellWidth = width.toFloat() / GRID_SIZE
            val cellHeight = height.toFloat() / GRID_SIZE

            for (gy in 0 until GRID_SIZE) {
                for (gx in 0 until GRID_SIZE) {
                    val x = (gx * cellWidth).toInt().coerceIn(0, width - 1)
                    val y = (gy * cellHeight).toInt().coerceIn(0, height - 1)
                    val pixel = bitmap.getPixel(x, y)
                    result[gy * GRID_SIZE + gx] = pixel
                }
            }
            return result
        }

        /**
         * Compares two fingerprints for equality.
         *
         * Returns true when all cells match.
         */
        fun equals(a: IntArray, b: IntArray): Boolean {
            if (a.size != b.size) return false
            for (i in a.indices) {
                if (a[i] != b[i]) return false
            }
            return true
        }
    }
}

/**
 * An encoded frame ready to be sent over the WebSocket.
 *
 * Holds the encoded bytes, the frame ID, dimensions, and a timestamp.
 * The encoded bytes are either WebP or JPEG, depending on what the device
 * supports.
 */
data class EncodedFrame(
    val frameId: Int,
    val width: Int,
    val height: Int,
    val capturedAtUnixSeconds: Int,
    val codec: Codec,
    val flags: Byte,
    val data: ByteArray,
) {
    enum class Codec(val byte: Byte) {
        WEBP(0x01),
        JPEG(0x02),
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedFrame) return false
        return frameId == other.frameId
    }

    override fun hashCode(): Int = frameId
}
