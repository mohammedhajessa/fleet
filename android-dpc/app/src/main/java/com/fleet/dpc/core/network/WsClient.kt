package com.fleet.dpc.core.network

import android.util.Log
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * OkHttp-based implementation of [RemoteTransport].
 *
 * The device initiates the outbound connection to the gateway. The gateway
 * never dials in. This is the only transport implementation; the interface
 * exists so tests can substitute a fake.
 *
 * Reconnection is handled by the remote session manager, not here. This class
 * connects, reports state, and disconnects when asked.
 */
class WsClient(
    private val client: OkHttpClient = defaultClient(),
) : RemoteTransport {

    companion object {
        private const val TAG = "WsClient"

        /**
         * Default OkHttp client with reasonable timeouts for a remote
         * session. The read timeout is 0 (infinite) because the connection
         * is long-lived and frames arrive at 1 Hz.
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    override var state: RemoteTransport.State = RemoteTransport.State.DISCONNECTED
        private set

    private var listener: RemoteTransport.Listener? = null

    override fun connect(url: String, token: String, listener: RemoteTransport.Listener) {
        connect(url, token, listener, emptyMap())
    }

    /**
     * Connects, adding any extra query parameters the endpoint expects.
     *
     * The file channel needs the device identifier alongside its credential: it
     * authenticates with the device's own enrollment secret rather than a
     * per-session token, so the gateway needs to know *which* device is
     * presenting it before it can check the digest.
     */
    override fun connect(
        url: String,
        token: String,
        listener: RemoteTransport.Listener,
        extraQuery: Map<String, String>,
    ) {
        this.listener = listener
        setState(RemoteTransport.State.CONNECTING)

        // Every value is encoded, including the token: the credential is opaque
        // and must not be assumed to be URL-safe.
        val params = buildList<Pair<String, String>> {
            add("token" to token)
            extraQuery.forEach { (key, value) -> add(key to value) }
        }
        val query = params.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, "UTF-8")}"
        }
        val request = Request.Builder()
            .url("$url?$query")
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.w(TAG, "connected to $url")
                setState(RemoteTransport.State.CONNECTED)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                listener?.onBinaryMessage(bytes.toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                listener?.onTextMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "closed: $reason")
                setState(RemoteTransport.State.DISCONNECTED)
                listener?.onClosed(reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "failure: ${t.message}")
                setState(RemoteTransport.State.FAILED)
                listener?.onClosed(t.message ?: "unknown error")
            }
        })
    }

    override fun sendBinary(data: ByteArray): Boolean {
        return webSocket?.send(data.toByteString()) ?: false
    }

    override fun sendText(text: String): Boolean {
        return webSocket?.send(text) ?: false
    }

    override fun queuedBytes(): Long = webSocket?.queueSize() ?: 0L

    override fun disconnect() {
        webSocket?.close(1000, "client disconnect")
        webSocket = null
        setState(RemoteTransport.State.DISCONNECTED)
    }

    private fun setState(newState: RemoteTransport.State) {
        state = newState
        listener?.onStateChanged(newState)
    }

    private fun ByteArray.toByteString(): okio.ByteString = okio.ByteString.of(*this)
}
