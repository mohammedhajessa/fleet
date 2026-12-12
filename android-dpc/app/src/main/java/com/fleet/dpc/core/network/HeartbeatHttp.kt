package com.fleet.dpc.core.network

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONObject

/** Bounded control-plane calls; APK downloads and file/screen transports are independent. */
internal class HeartbeatHttp(internal val client: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .writeTimeout(15, TimeUnit.SECONDS)
    .callTimeout(45, TimeUnit.SECONDS)
    .followRedirects(false).followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()) {

    fun post(server: String, path: String, body: JSONObject): JSONObject {
        require(handles(path)) { "Not a heartbeat control endpoint" }
        val request = Request.Builder().url(server.trimEnd('/') + path)
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return client.newCall(request).execute().use { response ->
            val payload = response.body
            // Preserve the status even when a proxy supplies HTML, without exposing its body.
            if (!response.isSuccessful) {
                val reason = runCatching {
                    val error = JSONObject(readBounded(payload))
                    safeFleetValidationError(error, response.code)
                        ?: error.optString("error").takeIf { it.isNotBlank() }
                }.getOrNull()
                throw HttpError(response.code, reason ?: "Fleet replied HTTP ${response.code}")
            }
            val text = readBounded(payload)
            if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    private fun readBounded(body: ResponseBody?): String {
        if (body == null) return ""
        if (body.contentLength() > MAX_REPLY_BYTES) throw IOException("Heartbeat response too large")
        val source = body.source()
        source.request(MAX_REPLY_BYTES + 1)
        if (source.buffer.size > MAX_REPLY_BYTES) throw IOException("Heartbeat response too large")
        return source.buffer.readUtf8()
    }

    companion object {
        private const val MAX_REPLY_BYTES = 1024L * 1024
        fun handles(path: String): Boolean = path == "/api/v1/fleet/android_dpc/heartbeat" ||
            path == "/api/v1/fleet/android_dpc/results"
    }
}
