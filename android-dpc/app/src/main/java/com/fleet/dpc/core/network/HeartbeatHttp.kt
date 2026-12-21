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
        return executeJson(builder.build(), signed = signer != null)
    }

    /** Sends an RFC 9421 self-signed POST /enroll proving possession of the Keystore key. */
    fun postSignedEnroll(server: String, body: JSONObject, signer: DeviceRequestSigner): JSONObject {
        require(!body.has("secret")) { "Legacy secret in signed enrollment" }
        val url = (server.trimEnd('/') + ENROLL).toHttpUrl()
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val builder = Request.Builder().url(url)
            .header("Accept", "application/json")
            .post(bytes.toRequestBody(DeviceRequestSigner.CONTENT_TYPE.toMediaType()))
        signer.sign(builder, url, bytes)
        return executeJson(builder.build(), signed = true)
    }

    fun get(server: String, path: String, signer: DeviceRequestSigner): JSONObject {
        require(path in signedGetPaths) { "Not a signed GET endpoint" }
        val url = (server.trimEnd('/') + path).toHttpUrl()
        val builder = Request.Builder().url(url)
            .header("Accept", "application/json")
            .get()
        signer.signGet(builder, url)
        return executeJson(builder.build(), signed = true)
    }

    private fun executeJson(request: Request, signed: Boolean): JSONObject {
        return client.newCall(request).execute().use { response ->
            val payload = response.body
            // Preserve the status without echoing server/proxy response fields.
            if (!response.isSuccessful) {
                val parsed = runCatching { JSONObject(readBounded(payload)) }.getOrNull()
                val structuredCode = if (response.code == 401) parsed?.optString("code").orEmpty() else ""
                val structuredHint = when (structuredCode) {
                    "clock_skew" -> "Device clock out of sync with Fleet (HTTP 401)"
                    "host_revoked" -> "Device was removed from Fleet — tap Reset enrollment (HTTP 401)"
                    else -> null
                }
                val clockHint = if (structuredHint == null && signed && response.code == 401) {
                    response.headers.getDate("Date")?.let { serverDate ->
                        val skewSeconds = kotlin.math.abs(System.currentTimeMillis() - serverDate.time) / 1000
                        if (skewSeconds > 30) "Device clock out of sync with Fleet (HTTP 401)" else null
                    }
                } else null
                val reason = structuredHint ?: clockHint ?: parsed?.let { safeFleetValidationError(it, response.code) }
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
        const val ENROLL = "/api/v1/fleet/android_dpc/enroll"
        const val INVENTORY = "/api/v1/fleet/android_dpc/inventory"
        const val COMMANDS_PENDING = "/api/v1/fleet/android_dpc/commands/pending"
        const val TRUSTED_COMPLETE = "/api/v1/fleet/android_dpc/trusted_enrollment/complete"
        const val TRUSTED_CONFIRM = "/api/v1/fleet/android_dpc/trusted_enrollment/confirm"
        const val RECOVERY_COMPLETE = "/api/v1/fleet/android_dpc/key_recovery/complete"
        const val RECOVERY_CONFIRM = "/api/v1/fleet/android_dpc/key_recovery/confirm"
        const val ROTATION_PREPARE = "/api/v1/fleet/android_dpc/key_rotation/prepare"
        const val ROTATION_COMPLETE = "/api/v1/fleet/android_dpc/key_rotation/complete"
        const val VERIFY_BINDING = "/api/v1/fleet/android_dpc/binding/verify"
        const val WAKE_REGISTER = "/remote/ws/wake/register"
        const val CATALOG = "/api/v1/fleet/android_dpc/catalog"
        private val signedKeyPaths = setOf(
            INVENTORY, TRUSTED_COMPLETE, TRUSTED_CONFIRM, RECOVERY_COMPLETE, RECOVERY_CONFIRM,
            ROTATION_PREPARE, ROTATION_COMPLETE, VERIFY_BINDING, WAKE_REGISTER,
        )
        private val signedGetPaths = setOf(CATALOG, COMMANDS_PENDING)
        private const val MAX_REPLY_BYTES = 1024L * 1024
        fun handles(path: String): Boolean = path == "/api/v1/fleet/android_dpc/heartbeat" ||
            path == "/api/v1/fleet/android_dpc/results"
    }
}
