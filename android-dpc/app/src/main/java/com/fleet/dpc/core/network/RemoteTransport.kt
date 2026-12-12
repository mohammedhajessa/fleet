package com.fleet.dpc.core.network

/**
 * Abstraction over the WebSocket connection to the remote gateway.
 *
 * The remote session manager speaks this interface, so the transport can be
 * mocked in tests and replaced without touching the session logic.
 *
 * All methods are non-blocking: they return immediately and deliver results
 * through callbacks. The transport guarantees that callbacks are invoked on
 * a background thread.
 */
interface RemoteTransport {

    /**
     * Connection state.
     */
    enum class State {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        RECONNECTING,
        FAILED,
    }

    /**
     * Callback for connection state changes.
     */
    interface Listener {
        fun onStateChanged(state: State)
        fun onBinaryMessage(data: ByteArray)
        fun onTextMessage(text: String)
        fun onClosed(reason: String)
    }

    /**
     * Current connection state.
     */
    val state: State

    /**
     * Connects to the given URL with the given token.
     *
     * The token is sent as a query parameter. The connection is established
     * asynchronously; the listener is notified of state changes.
     */
    fun connect(url: String, token: String, listener: Listener)

    /**
     * Connects with extra query parameters.
     *
     * The file channel needs the device identifier alongside its credential: it
     * authenticates with the agent's own enrollment secret rather than a
     * per-session token, so the gateway must know which device is presenting it
     * before it can check the digest.
     *
     * The default implementation drops the extras, which is correct for the
     * screen channel -- it authenticates with a session token that identifies
     * everything by itself.
     */
    fun connect(
        url: String,
        token: String,
        listener: Listener,
        extraQuery: Map<String, String>,
    ) = connect(url, token, listener)

    /**
     * Sends a binary message (encoded frame).
     *
     * Returns false when the message could not be sent (not connected, or
     * the send buffer is full).
     */
    fun sendBinary(data: ByteArray): Boolean

    /**
     * Sends a text message (control/JSON).
     *
     * Returns false when the message could not be sent.
     */
    fun sendText(text: String): Boolean

    /** Bytes currently queued by the WebSocket implementation. */
    fun queuedBytes(): Long = 0L

    /**
     * Disconnects the transport.
     *
     * The listener is notified with [State.DISCONNECTED].
     */
    fun disconnect()
}
