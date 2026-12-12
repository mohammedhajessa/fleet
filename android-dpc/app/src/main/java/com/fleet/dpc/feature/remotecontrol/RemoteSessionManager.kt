package com.fleet.dpc.feature.remotecontrol

import android.content.Context
import android.util.Log
import com.fleet.dpc.core.network.RemoteTransport
import com.fleet.dpc.feature.remotecontrol.FramePump
import com.fleet.dpc.feature.remotecontrol.RemoteInputController
import com.fleet.dpc.feature.remotecontrol.RemoteSessionMessages
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/**
 * Manages a single remote session: WebSocket connection, capture loop, and
 * control dispatch.
 *
 * The manager is created when the device receives a `start_remote_session`
 * command and destroyed when it receives `stop_remote_session` or when the
 * session ends. It runs entirely on background threads — no UI thread work.
 *
 * Stealth mode: no new notification, no status line change, no banner. The
 * pre-existing "Fleet DPC is managing this device" notification is unchanged.
 *
 * Reconnection uses bounded exponential backoff: 1s, 2s, 4s, 8s, 16s, max 30s.
 * There is no infinite retry loop — after 10 failed attempts, the session
 * reports itself as failed.
 */
class RemoteSessionManager(
    context: Context,
    private val transport: RemoteTransport,
    private val captureProvider: CaptureProvider,
) : RemoteTransport.Listener {

    companion object {
        private const val TAG = "RemoteSession"

        // Reconnection backoff.
        const val INITIAL_RECONNECT_DELAY_MS = 1000L
        const val MAX_RECONNECT_DELAY_MS = 30000L
        const val MAX_RECONNECT_ATTEMPTS = 10

        // Control message types.
        private const val MSG_INPUT = "input"
        private const val MSG_NAV = "nav"
        private const val MSG_PING = "ping"
        private const val MSG_STREAM = "stream"

        // Input kinds.
        private const val KIND_POINTER = "pointer"
        private const val KIND_TEXT = "text"
        private const val KIND_KEY = "key"

        // Stale click rejection.
        //
        // Frames arrive at the capture rate (one per second at the lowest
        // quality), and the viewer's stamp can legitimately lag the device's
        // counter by more than a frame or two while a frame is uploading. A
        // window of three frames rejected ordinary clicks as stale and made
        // control feel broken. Thirty frames is still half a minute behind at
        // one FPS, so a genuinely ancient click -- one aimed at a screen that
        // has long since changed -- stays rejected, while a live operator's
        // click takes a long time before it is dropped.
        const val ACCEPT_WINDOW_FRAMES = 30

        // Metrics report interval.
        const val METRICS_INTERVAL_MS = 1000L

        // How long the frame pump waits before polling the slot again when it
        // has nothing to send. Capture starts at one frame per second, so this
        // is far below the production rate of the buffer; it only bounds how
        // long a frame sits in the slot once it has been captured.
        const val FRAME_IDLE_DELAY_MS = 20L
    }

    private val running = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)
    private val lastSentFrameId = AtomicInteger(0)

    // The two session loops. Both are started once by start() and stopped by
    // stop(); they are never restarted, because a reconnect reuses the same
    // running session.
    private var frameThread: Thread? = null
    private var metricsThread: Thread? = null

    /**
     * The device→gateway half of the video path.
     *
     * Constructed once so its lambdas pin down the wiring that used to be
     * missing entirely: capture publishes into a slot, the pump takes it, and
     * only a frame that was actually written advances [lastSentFrameId] -- the
     * baseline for the stale-click window in [handleInput].
     */
    private val framePump = FramePump(
        frames = captureProvider.outgoingFrames,
        isRunning = { running.get() },
        isConnected = { transport.state == RemoteTransport.State.CONNECTED },
        send = { bytes -> transport.sendBinary(bytes) },
        onSent = { frameId -> lastSentFrameId.set(frameId) },
        onDropped = { frameId ->
            Log.w(TAG, "session $sessionUUID: frame $frameId dropped, send failed")
        },
        onError = { e ->
            Log.w(TAG, "session $sessionUUID: frame pump error: ${e.message}")
        },
    )

    private var sessionUUID: String = ""
    private var gatewayURL: String = ""
    private var deviceToken: String = ""
    private var quality: RemoteSessionQuality = RemoteSessionQuality.BALANCED

    // Metrics.
    @Volatile var inputEvents: Long = 0L
        private set
    @Volatile var maxInputMs: Long = 0L
        private set
    @Volatile var sumInputMs: Long = 0L
        private set

    private val inputController = RemoteInputController(context)

    /**
     * Starts the session.
     *
     * Connects to the gateway and starts the two session loops: the frame pump
     * (which begins sending as soon as the socket is up and the capture loop
     * has produced a frame) and the metrics reporter. Capture itself begins on
     * [RemoteTransport.State.CONNECTED].
     */
    fun start(
        sessionUUID: String,
        gatewayURL: String,
        deviceToken: String,
        quality: RemoteSessionQuality,
    ) {
        if (running.getAndSet(true)) return
        this.sessionUUID = sessionUUID
        this.gatewayURL = gatewayURL
        this.deviceToken = deviceToken
        this.quality = quality
        reconnectAttempts.set(0)

        Log.w(TAG, "session $sessionUUID starting; connecting to $gatewayURL")
        transport.connect(gatewayURL, deviceToken, this)

        // Both loops are started exactly once, here, rather than from the
        // CONNECTED callback. CONNECTED fires again after every reconnect, and
        // a loop spawned there is a new thread each time: after three network
        // blips the session would report metrics on four threads and pump
        // frames on four, each racing the others for the same single-slot
        // buffer. The loops themselves wait for the connection (the pump idles
        // until the transport is up), so starting them early costs nothing.
        startFrameLoop()
        startMetricsLoop()
    }

    /**
     * Stops the session.
     *
     * Disconnects the transport, stops the capture loop, interrupts both
     * session loops, and releases all resources.
     */
    fun stop() {
        if (!running.getAndSet(false)) return
        Log.w(TAG, "session $sessionUUID stopping")
        transport.disconnect()
        captureProvider.stop()
        frameThread?.interrupt()
        frameThread = null
        metricsThread?.interrupt()
        metricsThread = null
    }

    // ////////////////////////////////////////////////////////////
    // RemoteTransport.Listener

    override fun onStateChanged(state: RemoteTransport.State) {
        when (state) {
            RemoteTransport.State.CONNECTED -> {
                reconnectAttempts.set(0)
                // Capture (and only capture) starts here: the loops were
                // already started by start() and must not be spawned again --
                // CONNECTED fires once per reconnect.
                captureProvider.start()
                // A viewer that reconnects starts its sequence at 1 again, so the
                // counter from the previous connection must not be allowed to
                // reject its clicks as duplicates.
                inputController.resetInputState()
                sendState("live")
            }
            RemoteTransport.State.FAILED -> {
                scheduleReconnect()
            }
            else -> {}
        }
    }

    override fun onBinaryMessage(data: ByteArray) {
        // Binary messages from the gateway are not expected (video flows
        // device → gateway → viewer, never back). Ignore.
    }

    override fun onTextMessage(text: String) {
        try {
            val json = JSONObject(text)
            when (json.optString("type")) {
                MSG_INPUT -> handleInput(json)
                MSG_NAV -> inputController.handleNav(json)
                MSG_PING -> handlePing(json)
                // A new viewer attached with an empty canvas. Send it the screen
                // now, even though it has not changed.
                MSG_STREAM -> captureProvider.resendCurrentScreen()
                else -> Log.w(TAG, "unknown message type: ${json.optString("type")}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "failed to parse message: ${e.message}")
        }
    }

    override fun onClosed(reason: String) {
        if (running.get()) {
            Log.w(TAG, "connection closed: $reason")
            scheduleReconnect()
        }
    }

    // ////////////////////////////////////////////////////////////
    // Control message handlers

    private fun handleInput(json: JSONObject) {
        val seq = json.optInt("seq", 0)
        val frameId = json.optInt("frame_id", 0)
        val payload = json.optJSONObject("payload") ?: return

        // Ordering: deliberately none.
        //
        // Three attempts at rejecting duplicates on `seq` were made and all three
        // broke control, which is the signal that the check itself was wrong:
        //
        //   1. Strict monotonic. The viewer numbers its input from 1 and starts
        //      over every time its component mounts, so every click after a tab
        //      switch or a page reload was refused. Touch dead.
        //   2. A replay window. A viewer that has sent a handful of events has a
        //      small counter, so a restarted viewer sending 1, 2, 3 falls inside
        //      any window wide enough to be useful and is refused anyway.
        //   3. An explicit stream boundary. Correct in principle, and it still
        //      did not hold, because the boundary depends on a message surviving
        //      a relay path that can also drop it.
        //
        // The check protects against nothing real. The control channel is a
        // WebSocket over a single TCP connection, relayed one-to-one by the
        // gateway without reordering, so messages are delivered in order and
        // exactly once by construction. Duplicates cannot arrive from the
        // transport, so the only thing this ever did was refuse genuine input.
        //
        // The protection that does matter is the stale-frame check below: it is
        // what stops a click being applied to a screen that has moved on, and it
        // is keyed on the frame the operator actually saw.
        //
        // `seq` is still parsed and acknowledged, because the viewer uses it to
        // correlate, but it no longer gates anything.

        // Stale click rejection.
        if (frameId < lastSentFrameId.get() - ACCEPT_WINDOW_FRAMES) {
            sendAck(seq, false, "stale_frame")
            return
        }

        val startTime = System.currentTimeMillis()
        val kind = payload.optString("kind")

        when (kind) {
            KIND_POINTER -> inputController.handlePointerInput(payload)
            KIND_TEXT -> inputController.handleTextInput(payload)
            KIND_KEY -> inputController.handleKeyInput(payload)
        }

        // Update metrics.
        val elapsed = System.currentTimeMillis() - startTime
        inputEvents++
        sumInputMs += elapsed
        if (elapsed > maxInputMs) maxInputMs = elapsed

        // Ask for a fresh screen now that the input has been dispatched, rather
        // than waiting out the rest of the capture interval.
        //
        // This is what makes a tap feel answered: without it the operator waits
        // for the next poll to notice a change that has already happened. The
        // capture is deferred briefly so the gesture has been applied by the
        // time the screen is sampled -- see CaptureProvider.requestCaptureAfterInput.
        captureProvider.requestCaptureAfterInput()

        sendAck(seq, true, null)
    }

    private fun handlePing(json: JSONObject) {
        val t = json.optLong("t", 0)
        transport.sendText(RemoteSessionMessages.pong(t).toString())
    }

    // ////////////////////////////////////////////////////////////
    // Outgoing messages

    private fun sendAck(seq: Int, accepted: Boolean, reason: String?) {
        transport.sendText(RemoteSessionMessages.ack(seq, accepted, reason).toString())
    }

    private fun sendState(state: String) {
        transport.sendText(RemoteSessionMessages.state(state).toString())
    }

    private fun sendMetrics() {
        transport.sendText(RemoteSessionMessages.metrics(RemoteSessionMessages.Metrics(
            captureProvider.captureFrames,
            captureProvider.captureDropped,
            captureProvider.maxFrameMs,
            captureProvider.sumFrameMs,
            inputEvents,
            maxInputMs,
            sumInputMs,
        )).toString())
    }

    private fun sendError(code: String, message: String) {
        transport.sendText(RemoteSessionMessages.error(code, message).toString())
    }

    // ////////////////////////////////////////////////////////////
    // Frame loop

    /**
     * Starts the single frame loop. Called once, from [start].
     *
     * Before the pump existed nothing read the capture pipeline's encoded-frame
     * slot: frames were captured, encoded, and dropped on the device, and the
     * viewer held a live session with a permanently blank canvas reporting
     * 0 fps.
     */
    private fun startFrameLoop() {
        frameThread = Thread({ framePump.run(FRAME_IDLE_DELAY_MS) }, "remote-frame").apply {
            isDaemon = true
            start()
        }
    }

    // ////////////////////////////////////////////////////////////
    // Metrics loop

    /**
     * Starts the single metrics loop. Called once, from [start].
     *
     * Reports only while connected: a send on a closed socket fails silently,
     * and spinning through that failure every second for the whole life of a
     * disconnected session is work with no possible result. The counters are
     * cumulative, so whatever went missing is in the next report.
     */
    private fun startMetricsLoop() {
        metricsThread = Thread({
            while (running.get()) {
                try {
                    if (transport.state == RemoteTransport.State.CONNECTED) {
                        sendMetrics()
                    }
                    Thread.sleep(METRICS_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "metrics error: ${e.message}")
                }
            }
        }, "remote-metrics").apply {
            isDaemon = true
            start()
        }
    }

    // ////////////////////////////////////////////////////////////
    // Reconnection

    private fun scheduleReconnect() {
        if (!running.get()) return
        val attempts = reconnectAttempts.incrementAndGet()
        if (attempts > MAX_RECONNECT_ATTEMPTS) {
            Log.w(TAG, "max reconnection attempts reached, giving up")
            sendError("reconnect_failed", "max attempts reached")
            stop()
            return
        }
        val delay = (INITIAL_RECONNECT_DELAY_MS * (1 shl (attempts - 1)))
            .coerceAtMost(MAX_RECONNECT_DELAY_MS)
        Log.w(TAG, "reconnecting in ${delay}ms (attempt $attempts)")
        Thread({
            try {
                Thread.sleep(delay)
                if (running.get()) {
                    transport.connect(gatewayURL, deviceToken, this)
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "remote-reconnect").apply {
            isDaemon = true
            start()
        }
    }
}
