package com.fleet.dpc.core.network

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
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

    fun post(server: String, path: String, body: JSONObject, signer: DeviceRequestSigner? = null): JSONObject {
        require(handles(path) || (signer != null && path in signedKeyPaths)) { "Not a signed control endpoint" }
        val url = (server.trimEnd('/') + path).toHttpUrl()
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val contentType = if (signer == null) "application/json; charset=utf-8" else DeviceRequestSigner.CONTENT_TYPE
        val builder = Request.Builder().url(url)
            .header("Accept", "application/json")
            .post(bytes.toRequestBody(contentType.toMediaType()))
        if (signer != null) {
            require(!body.has("device_identifier") && !body.has("secret")) { "Legacy credentials in signed report" }
            signer.sign(builder, url, bytes)
        }
        return client.newCall(builder.build()).execute().use { response ->
            val payload = response.body
            // Preserve the status without echoing server/proxy response fields.
            if (!response.isSuccessful) {
                val reason = runCatching {
                    val error = JSONObject(readBounded(payload))
                    safeFleetValidationError(error, response.code)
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
        const val TRUSTED_COMPLETE = "/api/v1/fleet/android_dpc/trusted_enrollment/complete"
        const val TRUSTED_CONFIRM = "/api/v1/fleet/android_dpc/trusted_enrollment/confirm"
        const val RECOVERY_COMPLETE = "/api/v1/fleet/android_dpc/key_recovery/complete"
        const val RECOVERY_CONFIRM = "/api/v1/fleet/android_dpc/key_recovery/confirm"
        const val ROTATION_PREPARE = "/api/v1/fleet/android_dpc/key_rotation/prepare"
        const val ROTATION_COMPLETE = "/api/v1/fleet/android_dpc/key_rotation/complete"
        const val VERIFY_BINDING = "/api/v1/fleet/android_dpc/binding/verify"
        const val WAKE_REGISTER = "/remote/ws/wake/register"
        private val signedKeyPaths = setOf(
            TRUSTED_COMPLETE, TRUSTED_CONFIRM, RECOVERY_COMPLETE, RECOVERY_CONFIRM,
            ROTATION_PREPARE, ROTATION_COMPLETE, VERIFY_BINDING, WAKE_REGISTER,
        )
        private const val MAX_REPLY_BYTES = 1024L * 1024
        fun handles(path: String): Boolean = path == "/api/v1/fleet/android_dpc/heartbeat" ||
            path == "/api/v1/fleet/android_dpc/results"
    }
}
