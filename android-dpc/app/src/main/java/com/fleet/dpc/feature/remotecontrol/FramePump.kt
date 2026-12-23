package com.fleet.dpc.feature.remotecontrol

/**
 * Drains the capture pipeline's single encoded-frame slot onto the transport.
 *
 * The capture loop publishes into a one-slot buffer; this is the other half of
 * that handoff: take the newest frame, wrap it in its header, write it. Before
 * this class existed the capture side was complete and correct and nothing ever
 * read slot B -- frames were captured, encoded and dropped, the dashboard
 * reported 0 fps, and every log line in the system said the session was
 * healthy. The handoff between the two halves is the entire point of this
 * class.
 *
 * The take happens *before* the send, in one atomic step ([FrameSlot.clear]).
 * The tempting order -- peek, send, then clear -- erases whatever frame
 * arrived while the send was in flight, so every send could swallow the next
 * capture and the viewer would see roughly half the frames the device produced.
 * With take-first, a frame published during the send simply waits in the slot
 * for the next pass: latest-frame-wins, with no lost handoff.
 *
 * A frame whose send fails is dropped, not re-queued: the single slot is
 * latest-frame-wins by design, and re-sending a stale frame after a socket
 * hiccup shows the viewer a screen that is no longer there. [onSent] fires only
 * for frames that actually left the device, because it is what advances
 * `lastSentFrameId` -- the baseline the stale-click window is measured
 * against. Counting a frame the viewer never received would make fresh clicks
 * look stale.
 *
 * Pure Kotlin on purpose: no Android types, so the handoff is unit-testable on
 * the JVM. The wiring lives in [RemoteSessionManager].
 */
class FramePump(
    /** The single-slot buffer the capture loop publishes into. */
    private val frames: FrameSlot<EncodedFrame>,

    /** False once the session is stopping; the loop exits on the next pass. */
    private val isRunning: () -> Boolean,

    /**
     * While the socket is not up the pump idles without taking, so a frame
     * captured just before a drop is the first thing sent after reconnect
     * rather than a frame lost to the gap.
     */
    private val isConnected: () -> Boolean,

    /** Writes the encoded message; false means the frame did not go out. */
    private val send: (ByteArray) -> Boolean,

    /** Called with the id of a frame that was actually written. */
    private val onSent: (Int) -> Unit,

    /** Called with the id of a frame that was taken and then not written. */
    private val onDropped: (Int) -> Unit = {},

    /** Containment: one bad frame must not end the sending loop. */
    private val onError: (Exception) -> Unit = {},

    /** Injectable so tests do not actually wait. */
    private val sleep: (Long) -> Unit = { ms -> Thread.sleep(ms) },

    /**
     * Backpressure gate checked before taking a frame from the slot. When false
     * (e.g. OkHttp WebSocket queue already holds an unsent frame on a slow link),
     * the pump idles while newer captures overwrite [frames] (latest-frame-wins).
     */
    private val canSend: () -> Boolean = { true },

    /** Notifies adaptive bitrate control whenever a frame push is deferred by backpressure. */
    private val onBackpressured: () -> Unit = {},
) {

    /** What one pass of the pump did. */
    enum class Outcome {
        /** Nothing to send: disconnected, backpressured, or the slot was empty. */
        IDLE,

        /** A frame was written to the transport. */
        SENT,

        /** A frame was taken but did not go out; it is gone for good. */
        DROPPED,
    }

    /**
     * Takes at most one frame and attempts to send it.
     *
     * Never throws: an exception from the transport is contained here and
     * reported through [onError], because a dead frame loop looks exactly like
     * a dead session -- frames stop, fps reads zero, and nothing in the logs
     * says why.
     */
    fun pumpOnce(): Outcome {
        if (!isConnected()) return Outcome.IDLE
        if (!frames.isOccupied()) return Outcome.IDLE
        if (!canSend()) {
            onBackpressured()
            return Outcome.IDLE
        }
        // Atomic take: the slot is emptied before the send begins.
        val frame = frames.clear() ?: return Outcome.IDLE
        val written = try {
            send(SessionProtocol.encodeFrame(frame))
        } catch (e: Exception) {
            onError(e)
            onDropped(frame.frameId)
            return Outcome.DROPPED
        }
        if (!written) {
            onDropped(frame.frameId)
            return Outcome.DROPPED
        }
        onSent(frame.frameId)
        return Outcome.SENT
    }

    /**
     * Pumps until [isRunning] returns false.
     *
     * Only a successful send loops without sleeping -- the next frame may
     * already be in the slot, and draining it promptly is what keeps input-to-
     * screen latency at the capture rate rather than the capture rate plus a
     * poll delay. Idle and dropped passes sleep, so an empty screen or a dead
     * socket costs a short timer rather than a spinning core.
     */
    fun run(idleDelayMs: Long) {
        while (isRunning()) {
            val outcome = try {
                pumpOnce()
            } catch (e: Exception) {
                onError(e)
                Outcome.DROPPED
            }
            if (outcome == Outcome.SENT) continue
            try {
                sleep(idleDelayMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }
}
