package com.fleet.dpc.feature.heartbeat

import android.content.Context
import android.os.SystemClock
import com.fleet.dpc.core.persistence.DpcConfig
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/** Dedicated, same-origin WSS wake channel. Never shares a screen/file client or credentials URL. */
internal class WakeConnection(private val context: Context) {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS).writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var closed = false
    @Volatile var healthy = false
        private set
    @Volatile private var failures = 0
    @Volatile private var epoch = 0L
    @Volatile private var validUntil = 0L
    @Volatile private var scope: String? = null

    @Synchronized fun start() { if (!closed) worker.schedule({ connect() }, WakeTiming.initialMillis(Random.nextDouble()), TimeUnit.MILLISECONDS) }

    private fun connect() {
        if (closed || !DpcConfig.isEnrolled(context)) return
        val server = DpcConfig.serverUrl(context)?.trimEnd('/') ?: return
        val device = DpcConfig.deviceIdentifier(context) ?: return
        val secret = DpcConfig.secret(context) ?: return
        // Never send a device credential through plaintext HTTP or to a gateway
        // URL supplied by another origin. Local insecure labs use synthetic clients.
        if (!server.startsWith("https://")) { retry(); return }
        val identity = InventoryDeltaReporter.identity(server, device, secret)
        val attempt = ++epoch
        scope = identity
        try {
            val request = Request.Builder().url(server + "/remote/ws/wake/register")
                .header("Authorization", "Bearer $secret").header("X-Fleet-DPC-Device-Identifier", device)
                .post(ByteArray(0).toRequestBody(null)).build()
            val lease = client.newCall(request).execute().use { response ->
                // These statuses do NOT enter heartbeat's enrollment-clearing path.
                check(response.isSuccessful)
                val body = response.body ?: error("missing wake registration")
                check(body.contentLength() <= 4096)
                val source = body.source()
                source.request(4097)
                check(source.buffer.size <= 4096)
                JSONObject(source.buffer.readUtf8())
            }
            check(lease.optInt("version") == 1 && lease.optString("path") == "/remote/ws/wake")
            val token = lease.getString("token")
            check(token.matches(Regex("[0-9a-f]{64}")))
            val ttl = lease.getLong("expires_in_seconds").coerceIn(30, 900)
            validUntil = SystemClock.elapsedRealtime() + ttl * 1000
            val wsRequest = Request.Builder().url(server.replaceFirst("https://", "wss://") + "/remote/ws/wake")
                .header("Authorization", "Bearer $token").build()
            if (closed) return
            socket = client.newWebSocket(wsRequest, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (closed || epoch != attempt) return
                    if (text.length > 256) { webSocket.cancel(); return }
                    val message = runCatching { JSONObject(text) }.getOrNull() ?: run { webSocket.cancel(); return }
                    if (message.optInt("version") != 1) { webSocket.cancel(); return }
                    when (message.optString("type")) {
                        "ready" -> { healthy = true; WakeSignals.request() }
                        "wake" -> if (healthy) WakeSignals.request()
                        else -> webSocket.cancel()
                    }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.cancel() }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { lost(attempt) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { lost(attempt) }
            })
            worker.schedule({ if (epoch == attempt && !healthy) lost(attempt) }, 15, TimeUnit.SECONDS)
            worker.schedule({ if (epoch == attempt && healthy) failures = 0 }, 30, TimeUnit.SECONDS)
            // Also bound a connected socket which never receives validated ready.
            worker.schedule({
                if (!closed && epoch == attempt) lost(attempt)
            }, ttl, TimeUnit.SECONDS)
        } catch (_: Exception) { lost(attempt) }
    }

    @Synchronized private fun lost(attempt: Long) {
        if (epoch != attempt || closed) return
        epoch++
        val old = socket; socket = null; healthy = false; old?.cancel()
        WakeSignals.changed(); retry()
    }
    @Synchronized private fun retry() {
        if (!closed) worker.schedule({ connect() }, WakeTiming.retryMillis(failures++, Random.nextDouble()), TimeUnit.MILLISECONDS)
    }
    fun isHealthy(): Boolean {
        val server = DpcConfig.serverUrl(context)
        val device = DpcConfig.deviceIdentifier(context)
        val secret = DpcConfig.secret(context)
        if (server == null || device == null || secret == null || scope != InventoryDeltaReporter.identity(server.trimEnd('/'), device, secret)) {
            healthy = false
            socket?.cancel()
        }
        return healthy && SystemClock.elapsedRealtime() < validUntil
    }
    @Synchronized fun close() { closed = true; healthy = false; socket?.cancel(); worker.shutdownNow(); client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
}
