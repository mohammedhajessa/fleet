package com.fleet.dpc.core.network

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.text.SimpleDateFormat
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** HTTP entry points for Fleet enrollment, heartbeat, catalog, and APK retrieval. */
object DpcApi {
    internal val heartbeatHttp by lazy { HeartbeatHttp() }

    fun post(serverUrl: String, path: String, body: JSONObject): JSONObject {
        return request(serverUrl, path, "POST", body)
    }

    internal fun post(
        serverUrl: String,
        path: String,
        body: JSONObject,
        signer: DeviceRequestSigner?,
    ): JSONObject = heartbeatHttp.post(serverUrl, path, body, signer)

    internal fun postSignedEnroll(
        serverUrl: String,
        body: JSONObject,
        signer: DeviceRequestSigner,
    ): JSONObject = heartbeatHttp.postSignedEnroll(serverUrl, body, signer)

    internal fun getSigned(
        serverUrl: String,
        path: String,
        signer: DeviceRequestSigner,
    ): JSONObject = heartbeatHttp.get(serverUrl, path, signer)

    fun getAuthenticated(
        serverUrl: String,
        path: String,
        deviceIdentifier: String,
        secret: String,
    ): JSONObject {
        val url = URL(serverUrl.trimEnd('/') + path)
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("X-Fleet-DPC-Device-Identifier", deviceIdentifier)
            conn.setRequestProperty("Authorization", "Bearer $secret")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = if (text.isBlank()) JSONObject() else JSONObject(text)
            if (code !in 200..299) {
                throw HttpError(code, json.optString("error", "HTTP $code"))
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    fun request(serverUrl: String, path: String, method: String, body: JSONObject?): JSONObject {
        if (method == "POST" && body != null && HeartbeatHttp.handles(path)) {
            return heartbeatHttp.post(serverUrl, path, body)
        }
        val url = URL(serverUrl.trimEnd('/') + path)
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                val out: OutputStream = conn.outputStream
                try {
                    out.write(bytes)
                } finally {
                    out.close()
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream == null) "" else BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            val json = if (text.isBlank()) JSONObject() else JSONObject(text)
            if (code !in 200..299) {
                val err = safeFleetValidationError(json, code)
                    ?: json.optString("error").takeIf { it.isNotBlank() }
                    ?: "HTTP $code"
                throw HttpError(code, err)
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    // download streams the device-authenticated APK store file into destFile.
    // onProgress is invoked on the calling (background) thread with the bytes
    // written so far and the total size when the server reports it, so callers
    // can show a download progress indicator.
    internal fun download(
        apkUrl: String,
        deviceIdentifier: String,
        secret: String?,
        destFile: File,
        onProgress: (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
        expectedSha256: String? = null,
        keepGoing: () -> Boolean = { true },
        signer: DeviceRequestSigner? = null,
    ): Long {
        return ApkDownload().download(apkUrl, deviceIdentifier, secret, destFile, expectedSha256, onProgress, keepGoing, signer)
    }
}

class HttpError(val code: Int, message: String, val errorCode: String = "") : Exception(message)

/**
 * Fleet returns decoder failures in `errors[].reason`, not in `error`.
 * Only the JSON field path is safe to display: the rest of a server error may
 * contain submitted values, including device identifiers or credentials.
 */
internal fun safeFleetValidationError(response: JSONObject, code: Int): String? {
    if (response.optString("message") != "Bad request") return null
    val errors = response.optJSONArray("errors") ?: return null
    for (index in 0 until errors.length()) {
        val reason = errors.optJSONObject(index)?.optString("reason").orEmpty()
        val path = Regex("within \\\"(/(?:[A-Za-z_][A-Za-z_0-9]*|[0-9]+)(?:/(?:[A-Za-z_][A-Za-z_0-9]*|[0-9]+))*)\\\"")
            .find(reason)?.groupValues?.get(1) ?: continue
        return "Fleet rejected JSON field $path (HTTP $code)"
    }
    return "Fleet rejected request body (HTTP $code)"
}

/**
 * Estimates how far this device's clock is from the Fleet server's, in minutes.
 *
 * A device whose date is wrong cannot enroll, and the failure is misleading: the
 * TLS handshake fails on certificate validation and surfaces as a connection
 * error with no mention of time. Comparing the local clock against the server's
 * turns that into an actionable message.
 *
 * Trust the Date header only after the platform authenticates the Fleet server
 * over TLS. The probe sends no enrollment credential and follows no redirects.
 * If the local clock prevents TLS verification, return null; enrollment can
 * then give a date-specific hint without treating an unverified clock as trusted.
 */
fun serverTimeSkewMinutes(serverUrl: String): Int? {
    return try {
        val probe = URL(serverUrl)
        if (probe.protocol != "https" || probe.userInfo != null || probe.query != null) return null
        val conn = probe.openConnection() as HttpsURLConnection
        try {
            conn.requestMethod = "HEAD"
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = false
            val dateHeader = conn.getHeaderField("Date") ?: return null
            clockSkewFromServerDate(dateHeader, System.currentTimeMillis())
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        null
    }
}

internal fun clockSkewFromServerDate(dateHeader: String, nowMillis: Long): Int? =
    runCatching {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        format.isLenient = false
        val serverMillis = format.parse(dateHeader)?.time ?: return null
        // The caller allows for resolution and network latency.
        ((serverMillis - nowMillis) / 60_000L).toInt()
    }.getOrNull()

internal fun isCertificateDateFailure(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }.take(12).any {
        it is CertificateExpiredException || it is CertificateNotYetValidException ||
            it is CertPathValidatorException && (
                it.reason == CertPathValidatorException.BasicReason.EXPIRED ||
                    it.reason == CertPathValidatorException.BasicReason.NOT_YET_VALID
                )
    }
