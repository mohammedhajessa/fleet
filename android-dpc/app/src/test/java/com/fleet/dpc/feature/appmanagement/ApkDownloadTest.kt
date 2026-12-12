package com.fleet.dpc.feature.appmanagement

import com.fleet.dpc.core.network.ApkDownload
import com.fleet.dpc.core.network.ApkDownloadFailure
import com.fleet.dpc.core.network.DpcApi
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ApkDownloadTest {
    private val bytes = ByteArray(512 * 1024) { (it % 251).toByte() }
    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private class Connection(private val code: Int, private val headers: Map<String, String>, private val input: InputStream) : HttpURLConnection(URL("https://example.invalid/app.apk")) {
        var disconnected = false
        override fun getResponseCode() = code
        override fun getHeaderField(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
        override fun getContentLengthLong() = getHeaderField("Content-Length")?.toLong() ?: -1L
        override fun getInputStream() = input
        override fun connect() {}
        override fun disconnect() { disconnected = true; input.close() }
        override fun usingProxy() = false
    }
    private fun connection(data: ByteArray = bytes, code: Int = 200, extra: Map<String, String> = emptyMap(), input: InputStream = ByteArrayInputStream(data)) =
        Connection(code, mapOf("Content-Length" to data.size.toString(), "ETag" to "\"immutable-apk\"") + extra, input)
    private fun fixture(run: (File) -> Unit) {
        val directory = Files.createTempDirectory("apk-transfer-test-").toFile()
        try { run(File(directory, "app.apk")) } finally { directory.deleteRecursively() }
    }
    private fun broken(data: ByteArray): InputStream = object : ByteArrayInputStream(data) {
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            val value = super.read(buffer, off, len)
            if (value < 0) throw IOException("simulated connection reset with secret URL")
            return value
        }
    }

    @Test fun streamedDownloadChecksHashLengthAuthAndThrottlesProgress() = fixture { file ->
        val conn = connection(); var callbacks = 0
        val length = ApkDownload(open = { conn }, available = { Long.MAX_VALUE }).download(
            "https://example.invalid/app.apk", "device", "private-secret", file, sha(bytes), { _, _ -> callbacks++ })
        assertEquals(bytes.size.toLong(), length)
        assertArrayEquals(bytes, file.readBytes())
        assertEquals("Bearer private-secret", conn.getRequestProperty("Authorization"))
        assertEquals("device", conn.getRequestProperty("X-Fleet-DPC-Device-Identifier"))
        assertFalse(conn.instanceFollowRedirects)
        assertEquals(30_000, conn.readTimeout)
        assertTrue(callbacks <= 3)
        assertTrue(conn.disconnected)
        assertFalse(File(file.path + ".part").exists())
    }

    @Test fun interruptedTransferResumesAtTheVerifiedRangeInsteadOfRedownloading() = fixture { file ->
        val prefix = bytes.copyOfRange(0, 128 * 1024)
        val first = connection(input = broken(prefix))
        val second = connection(bytes.copyOfRange(prefix.size, bytes.size), 206,
            mapOf("Content-Range" to "bytes ${prefix.size}-${bytes.size - 1}/${bytes.size}"))
        val connections = ArrayDeque(listOf(first, second))
        ApkDownload(open = { connections.removeFirst() }, available = { Long.MAX_VALUE }, pause = {})
            .download("https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        assertEquals("bytes=${prefix.size}-", second.getRequestProperty("Range"))
        assertEquals("\"immutable-apk\"", second.getRequestProperty("If-Range"))
        assertArrayEquals(bytes, file.readBytes())
        assertTrue(first.disconnected && second.disconnected)
    }

    @Test fun serverIgnoringRangeReplacesPartialRatherThanAppending() = fixture { file ->
        val first = connection(input = broken(bytes.copyOfRange(0, 128 * 1024)))
        val second = connection()
        val connections = ArrayDeque(listOf(first, second))
        ApkDownload(open = { connections.removeFirst() }, available = { Long.MAX_VALUE }, pause = {})
            .download("https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun badRangeAndChecksumMismatchNeverPublishOrKeepAPartialApk() = fixture { file ->
        file.writeText("previous verified file")
        assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { connection(extra = mapOf("Content-Length" to bytes.size.toString())) }, available = { Long.MAX_VALUE })
                .download("https://example.invalid/app.apk", "d", "s", file, "f".repeat(64), { _, _ -> })
        }
        assertEquals("previous verified file", file.readText())
        assertFalse(File(file.path + ".part").exists())
        assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { connection(code = 206, extra = mapOf("Content-Range" to "bytes 20-30/50")) }, available = { Long.MAX_VALUE })
                .download("https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        }
        assertEquals("previous verified file", file.readText())
    }

    @Test fun insufficientStorageAndUnsupportedRedirectFailBeforeWritingApk() = fixture { file ->
        val conn = connection()
        val error = assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { conn }, available = { 1L }).download("https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        }
        assertTrue(error.message.orEmpty().contains("free storage"))
        assertFalse(file.exists()); assertTrue(conn.disconnected)
        assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { connection(code = 302, extra = mapOf("Location" to "https://other.invalid")) }, available = { Long.MAX_VALUE })
                .download("https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        }
        assertFalse(file.exists())
    }

    @Test fun transientErrorsAndTruncationHaveABoundedRetryBudgetWithoutLeakingUrls() = fixture { file ->
        var attempts = 0
        val error = assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { attempts++; connection(code = 503) }, available = { Long.MAX_VALUE }, pause = {})
                .download("https://private.invalid/secret-token", "device-secret", "bearer-secret", file, sha(bytes), { _, _ -> })
        }
        assertEquals(4, attempts)
        assertFalse(error.message.orEmpty().contains("secret"))
        assertFalse(file.exists()); assertFalse(File(file.path + ".part").exists())
        attempts = 0
        assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { attempts++; connection(input = ByteArrayInputStream(bytes.copyOf(100))) }, available = { Long.MAX_VALUE }, pause = {})
                .download("https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        }
        assertEquals(4, attempts)
        assertFalse(file.exists())
    }

    @Test fun unknownLengthWorksButSpaceExhaustionCancellationAndDeadlineStopSafely() = fixture { file ->
        val unknown = Connection(200, emptyMap(), ByteArrayInputStream(bytes))
        ApkDownload(open = { unknown }, available = { Long.MAX_VALUE }).download(
            "https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        assertArrayEquals(bytes, file.readBytes()); assertTrue(file.delete())
        assertThrows(InterruptedException::class.java) {
            ApkDownload(open = { connection() }, available = { Long.MAX_VALUE }).download(
                "https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> }, keepGoing = { false })
        }
        var time = 0L
        assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { connection() }, available = { Long.MAX_VALUE }, now = { time }).download(
                "https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> time = 7L * 60 * 60 * 1000 })
        }
        assertFalse(file.exists()); assertFalse(File(file.path + ".part").exists())
    }

    @Test fun diskExhaustionDuringStreamingStopsAndCleansOnlyPartialOutput() = fixture { file ->
        var checks = 0
        assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { connection() }, available = { if (++checks == 1) Long.MAX_VALUE else 1L })
                .download("https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        }
        assertFalse(file.exists()); assertFalse(File(file.path + ".part").exists())
    }

    @Test fun changedResumeValidatorCannotCombineTwoDifferentApks() = fixture { file ->
        val first = connection(input = broken(bytes.copyOfRange(0, 128 * 1024)))
        val second = connection(bytes.copyOfRange(128 * 1024, bytes.size), 206,
            mapOf("ETag" to "\"different-apk\"", "Content-Range" to "bytes 131072-${bytes.size - 1}/${bytes.size}"))
        val connections = ArrayDeque(listOf(first, second))
        assertThrows(ApkDownloadFailure::class.java) {
            ApkDownload(open = { connections.removeFirst() }, available = { Long.MAX_VALUE }, pause = {})
                .download("https://example.invalid/app.apk", "d", "s", file, sha(bytes), { _, _ -> })
        }
        assertFalse(file.exists()); assertFalse(File(file.path + ".part").exists())
    }

    @Test fun oneThousandMegabyteLoopbackDownloadKeepsControlPlaneResponsiveInBoundedMemory() = fixture { file ->
        // Synthetic bytes, not an Android-installable APK. No real device or Fleet endpoint is used.
        val size = 1_000_000_000L
        val zeroes = ByteArray(256 * 1024)
        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = size
        while (remaining > 0) { val n = minOf(remaining, zeroes.size.toLong()).toInt(); digest.update(zeroes, 0, n); remaining -= n }
        val expected = digest.digest().joinToString("") { "%02x".format(it) }
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        val workers = Executors.newFixedThreadPool(3)
        val client = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1); val release = CountDownLatch(1); val controlCalls = AtomicInteger()
        val running = AtomicBoolean(true)
        val failure = AtomicReference<Throwable>()
        val acceptor = Thread {
            try {
                while (running.get()) {
                    val socket = server.accept()
                    workers.execute {
                        try {
                            socket.use {
                                it.soTimeout = 30_000
                                val input = it.getInputStream()
                                fun line(): String {
                                    val text = StringBuilder()
                                    while (true) {
                                        val next = input.read()
                                        check(next >= 0) { "unexpected EOF in request" }
                                        if (next == 10) return text.toString().trimEnd('\r')
                                        check(text.length < 16_384)
                                        text.append(next.toChar())
                                    }
                                }
                                val route = line().split(' ')[1]
                                val headers = mutableMapOf<String, String>()
                                while (true) {
                                    val header = line(); if (header.isEmpty()) break
                                    headers[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
                                }
                                val length = headers["content-length"]?.toInt() ?: 0
                                check(input.readNBytes(length).size == length)
                                val output = it.getOutputStream()
                                if (route == "/apk") {
                                    check(headers["authorization"] == "Bearer test-secret")
                                    output.write("HTTP/1.1 200 OK\r\nContent-Length: $size\r\nConnection: close\r\n\r\n".toByteArray())
                                    output.write(zeroes); output.flush(); started.countDown()
                                    check(release.await(30, TimeUnit.SECONDS))
                                    var left = size - zeroes.size
                                    while (left > 0) { val n = minOf(left, zeroes.size.toLong()).toInt(); output.write(zeroes, 0, n); left -= n }
                                } else {
                                    check(route == "/api/v1/fleet/android_dpc/heartbeat")
                                    val body = "{\"ok\":true}".toByteArray()
                                    output.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                    output.write(body); controlCalls.incrementAndGet()
                                }
                                output.flush()
                            }
                        } catch (error: Throwable) { if (running.get()) failure.compareAndSet(null, error) }
                    }
                }
            } catch (error: Throwable) { if (running.get()) failure.compareAndSet(null, error) }
        }.apply { isDaemon = true; start() }
        try {
            val origin = "http://127.0.0.1:${server.localPort}"
            val download = client.submit<Long> { DpcApi.download("$origin/apk", "test-device", "test-secret", file, expectedSha256 = expected) }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            repeat(5) {
                assertFalse(download.isDone)
                assertTrue(DpcApi.post(origin, "/api/v1/fleet/android_dpc/heartbeat", JSONObject().put("sequence", it)).getBoolean("ok"))
            }
            release.countDown()
            assertEquals(size, download.get(120, TimeUnit.SECONDS))
            assertEquals(size, file.length())
            assertEquals(5, controlCalls.get())
            assertNull(failure.get())
            assertFalse(File(file.path + ".part").exists())
        } finally {
            running.set(false); release.countDown(); client.shutdownNow(); server.close(); workers.shutdownNow(); acceptor.join(5000)
            client.awaitTermination(10, TimeUnit.SECONDS); workers.awaitTermination(10, TimeUnit.SECONDS)
        }
    }
}
