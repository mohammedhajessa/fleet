package com.fleet.dpc.core.network

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

import okhttp3.HttpUrl.Companion.toHttpUrl

/** Constant-memory APK download data plane, independent of heartbeat HTTP calls and deadlines. */
internal class ApkDownload(
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val available: (File) -> Long = { it.usableSpace },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    companion object {
        private const val RESERVE_BYTES = 128L * 1024 * 1024
        private const val MAX_DURATION_MS = 6L * 60 * 60 * 1000
        private const val BUFFER_BYTES = 128 * 1024
    }

    /**
     * Streams the APK at `url` into `destination`, resuming a partial transfer when possible.
     *
     * When `signer` is supplied, each attempt is authenticated with a fresh RFC 9421 GET signature;
     * otherwise legacy `device` and `secret` headers are sent. When `expectedSha256` is set, the
     * digest is verified while streaming, so a normal download needs no second full-file pass.
     * `progress` receives the bytes written and the total size when known. `keepGoing` is polled
     * during the transfer so the caller can cancel it.
     *
     * @return the number of bytes written.
     */
    fun download(url: String, device: String, secret: String?, destination: File,
        expectedSha256: String?, progress: (Long, Long?) -> Unit,
        keepGoing: () -> Boolean = { true }, signer: DeviceRequestSigner? = null): Long {
        require(signer != null || !secret.isNullOrBlank()) { "APK download requires signing key or legacy secret" }
        require(expectedSha256.isNullOrBlank() || expectedSha256.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid APK checksum" }
        val parent = checkNotNull(destination.parentFile)
        check(parent.isDirectory || parent.mkdirs()) { "APK staging directory is unavailable" }
        val partial = File(parent, destination.name + ".part")
        if (partial.exists()) check(partial.delete()) { "Old partial APK could not be cleared" }
        val start = now()
        var total: Long? = null
        var validator: String? = null
        var lastProgress = Long.MIN_VALUE
        fun checkActive() {
            if (Thread.currentThread().isInterrupted || !keepGoing()) throw InterruptedException("App download cancelled")
            if (now() - start >= MAX_DURATION_MS) throw ApkDownloadFailure("APK download exceeded the six-hour transfer budget")
        }
        fun space(written: Long) {
            val size = total ?: written
            if (size > (Long.MAX_VALUE - RESERVE_BYTES) / 2) throw ApkDownloadFailure("APK size exceeds device storage limits")
            // Remaining download, a PackageInstaller staging copy, and a safety margin.
            val needed = (size - written).coerceAtLeast(0) + size + RESERVE_BYTES
            if (available(parent) < needed) throw ApkDownloadFailure("Not enough free storage for APK download and installation staging")
        }
        try {
            for (attempt in 0..3) {
                checkActive()
                var written = partial.takeIf { it.isFile }?.length() ?: 0L
                val offset = if (validator != null) written else 0L
                if (offset == 0L) written = 0L
                val conn = open(URL(url))
                try {
                    conn.instanceFollowRedirects = false // Never forward device credentials across a redirect.
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 30_000
                    if (signer != null) {
                        signer.signGetHeaders(url.toHttpUrl()).forEach { (name, value) ->
                            conn.setRequestProperty(name, value)
                        }
                    } else {
                        conn.setRequestProperty("X-Fleet-DPC-Device-Identifier", device)
                        conn.setRequestProperty("Authorization", "Bearer $secret")
                    }
                    conn.setRequestProperty("Accept", "application/vnd.android.package-archive")
                    conn.setRequestProperty("Accept-Encoding", "identity")
                    if (offset > 0L) {
                        conn.setRequestProperty("Range", "bytes=$offset-")
                        conn.setRequestProperty("If-Range", validator)
                    }
                    val code = conn.responseCode
                    if (code in listOf(408, 429, 500, 502, 503, 504)) throw IOException("Transient APK HTTP failure")
                    if (code != 200 && code != 206) throw ApkDownloadFailure("APK download failed with HTTP $code")
                    val length = conn.contentLengthLong.takeIf { it >= 0L }
                    val responseValidator = conn.getHeaderField("ETag")?.takeUnless { it.startsWith("W/") }
                        ?: conn.getHeaderField("Last-Modified")
                    if (code == 206) {
                        if (responseValidator != null && responseValidator != validator) {
                            throw ApkDownloadFailure("APK content changed during resumed transfer")
                        }
                        val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(conn.getHeaderField("Content-Range").orEmpty())
                            ?: throw ApkDownloadFailure("APK server returned an invalid resume range")
                        val from = range.groupValues[1].toLongOrNull()
                        val to = range.groupValues[2].toLongOrNull()
                        val size = range.groupValues[3].toLongOrNull()
                        if (offset == 0L || from != offset || to == null || size == null || to < offset ||
                            to >= size || (total != null && total != size) || (length != null && length != to - offset + 1)) {
                            throw ApkDownloadFailure("APK server returned a mismatched resume range")
                        }
                        total = size
                    } else {
                        written = 0L // A server that ignores `Range` must replace, never append.
                        total = length
                    }
                    validator = responseValidator
                    space(written)
                    progress(written, total)
                    val digest = MessageDigest.getInstance("SHA-256")
                    if (written > 0L) partial.inputStream().use { input ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                    var nextSpaceCheck = written
                    conn.inputStream.use { input ->
                        partial.outputStreamAppend(written > 0L).use { output ->
                            val buffer = ByteArray(BUFFER_BYTES)
                            while (true) {
                                checkActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                if (total != null && count.toLong() > total - written) throw ApkDownloadFailure("APK response exceeds its declared size")
                                if (written >= nextSpaceCheck) { space(written); nextSpaceCheck = written + 8L * 1024 * 1024 }
                                output.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                written += count
                                val tick = now()
                                if (lastProgress == Long.MIN_VALUE || tick - lastProgress >= 250) {
                                    progress(written, total); lastProgress = tick
                                }
                            }
                            output.fd.sync()
                        }
                    }
                    if (total != null && written != total) throw IOException("APK response ended early")
                    if (written == 0L) throw ApkDownloadFailure("APK download is empty")
                    checkActive()
                    // Verify while streaming, so normal downloads need no second full-file pass.
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!expectedSha256.isNullOrBlank() && !actual.equals(expectedSha256, true)) {
                        throw ApkDownloadFailure("APK SHA-256 verification failed; installation was not attempted")
                    }
                    check(partial.renameTo(destination)) { "Verified APK could not be staged" }
                    progress(written, total ?: written)
                    return written
                } catch (error: IOException) {
                    if (attempt == 3) throw ApkDownloadFailure("APK transfer failed after four attempts; check network connectivity")
                    checkActive()
                    pause((attempt + 1) * 1_000L)
                } finally {
                    conn.disconnect()
                }
            }
            error("unreachable")
        } finally {
            partial.delete() // Delete only this operation's private partial file.
        }
    }

    private fun File.outputStreamAppend(append: Boolean) = java.io.FileOutputStream(this, append)
}

/** Failure whose message contains only credential-free diagnostics safe to show in Fleet. */
internal class ApkDownloadFailure(message: String) : IllegalStateException(message)
