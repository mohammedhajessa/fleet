package com.fleet.dpc.feature.filemanagement

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.util.Base64
import android.util.Log
import com.fleet.dpc.core.network.RemoteTransport
import com.fleet.dpc.core.network.WsClient
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.filemanagement.DirectoryIndex
import com.fleet.dpc.feature.filemanagement.FileLiveResponse
import com.fleet.dpc.feature.filemanagement.fileRootsReporter
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import org.json.JSONArray
import org.json.JSONObject

/** Owns file-channel transfers and answers requests within the device's allowed roots. */
class FileSessionManager(
    context: Context,
    private val transport: RemoteTransport = WsClient(),
) : RemoteTransport.Listener {
    companion object {
        private const val TAG = "FileSessionManager"
        private const val DEFAULT_LIMIT = 100
        private const val MAX_LIMIT = 250
        private const val MAX_BATCH = 5000
        private const val CHUNK_SIZE = 256 * 1024
        private const val MAX_QUEUED_BYTES = 2L * 1024 * 1024

        /** Must match the route the gateway registers. */
        const val FILE_DEVICE_PATH = "/remote/ws/files/device"

        /** Bounded reconnect limit for on-demand scoped file sessions. */
        const val MAX_SCOPED_RECONNECT_ATTEMPTS = 5
    }

    private data class Entry(
        val file: File,
        val name: String,
        val directory: Boolean,
        val size: Long,
        val modified: Long,
        val mime: String,
    )
    private data class Cursor(val snapshot: Long, val key: String, val name: String)
    private data class Upload(
        val destination: File,
        val temporary: File,
        val expectedSize: Long,
        val handle: RandomAccessFile,
        var offset: Long,
    )

    private val appContext = context.applicationContext
    private val directoryIndex = DirectoryIndex(appContext)
    private val metadataExecutor = Executors.newSingleThreadExecutor()
    private val transferExecutor = Executors.newFixedThreadPool(2)
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val running = AtomicBoolean(false)
    private val uploads = ConcurrentHashMap<String, Upload>()
    private val transferCancels = ConcurrentHashMap<String, AtomicBoolean>()
    private val pageCache = object : LinkedHashMap<String, String>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > 24
    }

    @Volatile private var latestBrowse: Future<*>? = null
    @Volatile private var gatewayURL = ""
    @Volatile private var token = ""
    @Volatile private var deviceIdentifier = ""
    @Volatile private var scopedSession = false
    @Volatile private var sessionUUID = ""
    @Volatile private var reconnectAttempt = 0

    private val roots: List<File> by lazy {
        buildList {
            @Suppress("DEPRECATION")
            val shared = Environment.getExternalStorageDirectory()
            if (shared.exists() && shared.canRead()) add(shared.canonicalFile)
            appContext.getExternalFilesDir(null)?.canonicalFile?.let {
                if (it.exists() && it.canRead() && none { root -> root == it }) add(it)
            }
        }.distinctBy { it.path }
    }
    private val rootReporter = fileRootsReporter(appContext) { roots }

    /**
     * Opens an on-demand scoped file session using the short-lived per-session
     * token delivered via `start_file_session` (Keystore-enrolled devices never
     * hold a static enrollment secret).
     */
    fun startScoped(sessionUUID: String, wsURL: String, sessionToken: String) {
        if (sessionUUID.isBlank() || wsURL.isBlank() || sessionToken.isBlank()) {
            Log.w(TAG, "not opening scoped file session: missing session_uuid, gateway_url, or token")
            return
        }
        this.sessionUUID = sessionUUID
        gatewayURL = wsURL.trim()
        token = sessionToken.trim()
        deviceIdentifier = ""
        scopedSession = true
        reconnectAttempt = 0
        running.set(true)
        connectNow()
        Log.w(TAG, "scoped file session $sessionUUID opening to $gatewayURL")
    }

    /**
     * Legacy static-secret file channel entry point (retained for compatibility
     * with pre-Keystore deployments; no-op on Keystore-enrolled devices).
     */
    fun start(gatewayBaseURL: String) {
        val identifier = DpcConfig.deviceIdentifier(appContext)
        val secret = DpcConfig.secret(appContext)
        if (identifier.isNullOrEmpty() || secret.isNullOrEmpty()) {
            Log.w(
                TAG,
                "not opening legacy file channel: this agent uses Keystore authentication (on-demand file sessions)",
            )
            return
        }

        scopedSession = false
        sessionUUID = ""
        gatewayURL = gatewayBaseURL.trimEnd('/') + FILE_DEVICE_PATH
        deviceIdentifier = identifier
        token = secret
        reconnectAttempt = 0
        running.set(true)
        connectNow()
        Log.w(TAG, "file channel opening to $gatewayURL")
    }

    private fun connectNow() {
        if (scopedSession) {
            transport.connect(gatewayURL, token, this)
        } else {
            transport.connect(
                gatewayURL,
                token,
                this,
                mapOf("device_identifier" to deviceIdentifier),
            )
        }
    }

    fun isOpen(gatewayBaseURL: String): Boolean =
        running.get() && (scopedSession || gatewayURL == gatewayBaseURL.trimEnd('/') + FILE_DEVICE_PATH)

    fun stop() {
        if (!running.getAndSet(false)) return
        latestBrowse?.cancel(true)
        transferCancels.values.forEach { it.set(true) }
        uploads.values.forEach {
            runCatching { it.handle.close() }
            runCatching { it.temporary.delete() }
        }
        uploads.clear()
        transport.disconnect()
        metadataExecutor.shutdownNow()
        transferExecutor.shutdownNow()
        scheduler.shutdownNow()
        directoryIndex.close()
    }

    override fun onStateChanged(state: RemoteTransport.State) {
        if (state == RemoteTransport.State.CONNECTED) reconnectAttempt = 0
    }

    override fun onBinaryMessage(data: ByteArray) {
        transferExecutor.execute {
            runCatching { handleUploadChunk(data) }
                .onFailure { Log.w(TAG, "upload chunk failed", it) }
        }
    }

    override fun onTextMessage(text: String) {
        val request = runCatching { JSONObject(text) }.getOrElse {
            sendError("", "invalid JSON request")
            return
        }
        val requestId = request.optString("request_id")
        when (request.optString("type")) {
            "files.roots" -> submit(requestId) { reply(requestId, "files.roots.result", buildRoots()) }
            "files.access" -> submit(requestId) { reply(requestId, "files.access.result", buildAccess()) }
            "files.list" -> {
                latestBrowse?.cancel(true)
                latestBrowse = metadataExecutor.submit {
                    runRequest(requestId) {
                        reply(requestId, "files.list.result", buildList(request))
                    }
                }
            }
            "files.thumbnail" -> submit(requestId) { reply(requestId, "files.thumbnail.result", buildThumbnail(request)) }
            "files.mkdir" -> submit(requestId) { reply(requestId, "files.mkdir.result", buildMkdir(request)) }
            "files.rename", "files.move" -> submit(requestId) { reply(requestId, "files.move.result", buildMove(request)) }
            "files.copy" -> submit(requestId) { reply(requestId, "files.copy.result", buildCopy(request)) }
            "files.delete" -> submit(requestId) { reply(requestId, "files.delete.result", buildDelete(request)) }
            "files.download.start" ->
                transferExecutor.execute { runRequest(requestId) { handleDownload(request) } }
            "files.upload.start" ->
                transferExecutor.execute { runRequest(requestId) { handleUploadStart(request) } }
            "files.upload.finish" ->
                transferExecutor.execute { runRequest(requestId) { handleUploadFinish(request) } }
            "files.transfer.pause" -> markTransferStopped(request)
            "files.transfer.cancel" -> submit(requestId) {
                markTransferStopped(request)
                handleTransferCancel(request)
            }
            else -> sendError(requestId, "unsupported file request")
        }
    }

    override fun onClosed(reason: String) {
        if (!running.get()) return
        val attempt = reconnectAttempt++
        if (scopedSession && attempt >= MAX_SCOPED_RECONNECT_ATTEMPTS) {
            Log.w(TAG, "scoped file session $sessionUUID closed permanently after $attempt reconnects ($reason)")
            stop()
            return
        }
        val delay = min(30L, 1L shl min(attempt, 5))
        runCatching {
            scheduler.schedule({
                if (running.get()) connectNow()
            }, delay, TimeUnit.SECONDS)
        }
    }

    /**
     * Sends one answer on the live channel, keeping the envelope in one place.
     *
     * The builders return a bare payload because the queued request/response
     * path stores exactly that payload. Wrapping happens here, so the type and
     * the request id cannot be forgotten by one caller and not the other.
     */
    private fun reply(requestId: String, type: String, payload: JSONObject) {
        send(FileLiveResponse.success(requestId, type, payload))
    }

    /**
     * Answers one queued file request, as stored by the dashboard.
     *
     * This is what replaces a connection for browsing. The device is already
     * waking up on the heartbeat timer, so a directory listing is one beat away
     * and nothing has to be held open between the two sides -- which is what
     * made the streaming design unworkable through a tunnel that drops idle
     * connections.
     *
     * Returns the same {ok, response, error_message} shape the server records,
     * so a failure is an answer rather than a dropped request.
     */
    fun executeFileRequest(op: String, params: JSONObject): JSONObject = try {
        val payload = when (op) {
            "files.access" -> buildAccess()
            "files.roots" -> buildRoots()
            "files.list" -> buildList(params)
            "files.thumbnail" -> buildThumbnail(params)
            // Organising is a question too: make this folder, move that file.
            // Answering on a heartbeat costs a round trip and buys the same
            // durability -- a dropped tunnel no longer loses a rename.
            "files.mkdir" -> buildMkdir(params)
            "files.rename", "files.move" -> buildMove(params)
            "files.copy" -> buildCopy(params)
            "files.delete" -> buildDelete(params)
            else -> throw IllegalArgumentException("unsupported file operation: $op")
        }
        JSONObject().put("ok", true).put("response", payload)
    } catch (e: Exception) {
        // Reported, not thrown: an unanswered request would sit pending until it
        // expired, and an operator watching a spinner learns less from a timeout
        // than from the actual reason.
        Log.w(TAG, "file request $op failed", e)
        JSONObject().put("ok", false).put("error_message", e.message ?: e.javaClass.simpleName)
    }

    private fun submit(requestId: String, block: () -> Unit) {
        metadataExecutor.execute { runRequest(requestId, block) }
    }

    private fun runRequest(requestId: String, block: () -> Unit) {
        try {
            block()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            sendError(requestId, publicError(e))
        }
    }

    /**
     * Builds the storage-roots answer.
     *
     * Returns rather than sends, because two callers want this: the live channel
     * and the queued request/response path. Computing it twice would let the two
     * drift, and the one that matters least is the one nobody notices breaking.
     */
    fun buildRoots(): JSONObject = rootReporter.buildRoots()

    fun buildAccess(): JSONObject = rootReporter.buildAccess()

    fun buildList(request: JSONObject): JSONObject {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            throw SecurityException("incremental listing requires Android 8 or newer")
        }
        val requestId = request.optString("request_id")
        val directory = resolve(request.getString("path"), true)
        val limit = request.optInt("limit", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val sort = request.optString("sort", "name")
        val descending = request.optString("direction", "asc") == "desc"
        val query = request.optString("query").trim().lowercase()
        val filter = request.optString("filter", "all")
        val snapshot = directory.lastModified()
        val cursor = decodeCursor(request.optString("cursor"))
        if (cursor != null && cursor.snapshot != snapshot) {
            throw IllegalStateException("directory changed; refresh the listing")
        }

        val cacheKey = listOf(directory.path, limit, sort, descending, query, filter,
            request.optString("cursor"), snapshot).joinToString("|")
        synchronized(pageCache) {
            // Reused rather than recomputed, but still returned as an object: the
            // queued request/response path stores the payload, so a cache hit has
            // to be able to hand one back, not just put bytes on a socket.
            pageCache[cacheKey]?.let { return JSONObject(it) }
        }

        directoryIndex.ensure(directory, snapshot) { accept ->
            Files.newDirectoryStream(directory.toPath()).use { stream ->
                for (child in stream) {
                    if (Thread.interrupted()) throw InterruptedException()
                    val entry = toEntry(child.toFile()) ?: continue
                    accept(entry.toIndexedRecord())
                }
            }
        }
        val indexedPage = directoryIndex.page(
            directory.path, snapshot, limit, sort, descending, query, filter,
            cursor?.key, cursor?.name,
        )
        val page = indexedPage.entries
        val hasMore = indexedPage.hasMore
        val entries = JSONArray()
        page.forEach { entries.put(entryJSON(it)) }
        val nextCursor = if (hasMore && page.isNotEmpty()) {
            encodeCursor(Cursor(snapshot, indexedSortKey(page.last(), sort), page.last().name))
        } else null
        val response = JSONObject().put("path", directory.path)
            .put("snapshot", snapshot.toString()).put("entries", entries)
            .put("has_more", hasMore).put("next_cursor", nextCursor ?: JSONObject.NULL)
            .put("free_bytes", directory.freeSpace).put("total_bytes", directory.totalSpace)
        synchronized(pageCache) { pageCache[cacheKey] = response.toString() }
        return response
    }

    private fun entryComparator(sort: String, descending: Boolean): Comparator<Entry> {
        val base = compareBy<Entry>({ sortKey(it, sort) }, { it.name.lowercase() }, { it.name })
        return if (descending) base.reversed() else base
    }

    private fun compareCursor(entry: Entry, cursor: Cursor, sort: String, descending: Boolean): Int {
        val value = compareValues(sortKey(entry, sort), cursor.key).let {
            if (it == 0) compareValues(entry.name, cursor.name) else it
        }
        return if (descending) -value else value
    }

    private fun sortKey(entry: Entry, sort: String): String = when (sort) {
        "date" -> entry.modified.toString().padStart(20, '0')
        "size" -> entry.size.toString().padStart(20, '0')
        "type" -> entry.mime
        else -> entry.name.lowercase()
    }

    private fun toEntry(file: File): Entry? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (!isAllowed(canonical) || Files.isSymbolicLink(file.toPath())) return null
        val directory = canonical.isDirectory
        val mime = if (directory) "inode/directory" else
            java.net.URLConnection.guessContentTypeFromName(canonical.name)
                ?: "application/octet-stream"
        return Entry(canonical, canonical.name, directory,
            if (directory) 0 else canonical.length(), canonical.lastModified(), mime)
    }

    private fun entryJSON(entry: Entry): JSONObject = JSONObject()
        .put("name", entry.name).put("path", entry.file.path)
        .put("directory", entry.directory).put("size", entry.size)
        .put("modified", entry.modified).put("mime", entry.mime)
        .put("readable", entry.file.canRead()).put("writable", entry.file.canWrite())
    private fun Entry.toIndexedRecord() = DirectoryIndex.Record(
        name, file.path, directory, size, modified, mime, file.canRead(), file.canWrite(),
    )

    private fun entryJSON(entry: DirectoryIndex.Record): JSONObject = JSONObject()
        .put("name", entry.name).put("path", entry.path)
        .put("directory", entry.directory).put("size", entry.size)
        .put("modified", entry.modified).put("mime", entry.mime)
        .put("readable", entry.readable).put("writable", entry.writable)

    private fun indexedSortKey(entry: DirectoryIndex.Record, sort: String): String = when (sort) {
        "date" -> entry.modified.toString().padStart(20, '0')
        "size" -> entry.size.toString().padStart(20, '0')
        "type" -> entry.mime.lowercase()
        else -> entry.name.lowercase()
    }


    private fun matchesFilter(entry: Entry, filter: String): Boolean {
        if (entry.directory || filter == "all") return true
        return when (filter) {
            "image" -> entry.mime.startsWith("image/")
            "video" -> entry.mime.startsWith("video/")
            "audio" -> entry.mime.startsWith("audio/")
            "document" -> entry.mime.startsWith("text/") ||
                entry.mime.contains("pdf") || entry.mime.contains("document")
            else -> true
        }
    }

    fun buildThumbnail(request: JSONObject): JSONObject {
        val file = resolve(request.getString("path"), false)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) throw IllegalArgumentException("preview is unavailable")
        var sample = 1
        while (bounds.outWidth / sample > 256 || bounds.outHeight / sample > 256) sample *= 2
        val bitmap = BitmapFactory.decodeFile(file.path,
            BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IllegalArgumentException("preview could not be decoded")
        val output = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, output)
        bitmap.recycle()
        if (output.size() > 96 * 1024) throw IllegalStateException("preview is too large")
        return JSONObject()
            .put("mime", "image/jpeg")
            .put("data", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
    }

    private fun buildMkdir(request: JSONObject): JSONObject {
        val created = File(resolve(request.getString("path"), true),
            safeName(request.getString("name")))
        if (!created.mkdir()) throw IllegalStateException("folder could not be created")
        return mutationResult()
    }

    private fun buildMove(request: JSONObject): JSONObject {
        val sources = operationSources(request)
        val destination = request.getString("destination")
        val failures = JSONArray()
        var applied = 0
        sources.forEachIndexed { index, source ->
            // Per-item, so one unreadable file cannot abandon the rest. The
            // batch's outcome is then reported rather than guessed at: an
            // operator who moved twenty files and lost one needs to know which.
            try {
                val target = operationTarget(destination, source, sources.size > 1)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    throw IllegalStateException("move requires Android 8 or newer")
                }
                try {
                    Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(source.toPath(), target.toPath())
                }
                applied++
            } catch (e: Exception) {
                failures.put(JSONObject().put("path", source.path).put("error", publicError(e)))
            }
            if (index % 50 == 0) sendProgress(request, index + 1, sources.size)
        }
        return mutationResult(applied, failures)
    }

    private fun buildCopy(request: JSONObject): JSONObject {
        val sources = operationSources(request)
        val destination = request.getString("destination")
        val failures = JSONArray()
        var applied = 0
        sources.forEachIndexed { index, source ->
            try {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    throw IllegalStateException("folder copy requires Android 8 or newer")
                }
                copyTree(source.toPath(), operationTarget(destination, source, sources.size > 1).toPath())
                applied++
            } catch (e: Exception) {
                failures.put(JSONObject().put("path", source.path).put("error", publicError(e)))
            }
            if (index % 50 == 0) sendProgress(request, index + 1, sources.size)
        }
        return mutationResult(applied, failures)
    }

    private fun operationSources(request: JSONObject): List<File> {
        val paths = request.optJSONArray("paths") ?: JSONArray().put(request.getString("path"))
        if (paths.length() > MAX_BATCH) throw IllegalArgumentException("batch is limited to $MAX_BATCH items")
        return (0 until paths.length()).map { resolve(paths.getString(it), false) }
    }

    private fun operationTarget(destination: String, source: File, batch: Boolean): File {
        if (!batch) return resolveDestination(destination)
        val directory = resolve(destination, true)
        return resolveDestination(File(directory, source.name).path)
    }

    private fun buildDelete(request: JSONObject): JSONObject {
        val paths = request.optJSONArray("paths") ?: JSONArray().put(request.getString("path"))
        if (paths.length() > MAX_BATCH) throw IllegalArgumentException("batch is limited to $MAX_BATCH items")
        val failures = JSONArray()
        var applied = 0
        for (i in 0 until paths.length()) {
            if (Thread.interrupted()) throw InterruptedException()
            val raw = paths.getString(i)
            try {
                val file = resolve(raw, false)
                if (roots.any { it == file }) throw SecurityException("a storage root cannot be deleted")
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    throw IllegalStateException("folder deletion requires Android 8 or newer")
                }
                deleteTree(file.toPath())
                applied++
            } catch (e: Exception) {
                failures.put(JSONObject().put("path", raw).put("error", publicError(e)))
            }
            if (i % 50 == 0) sendProgress(request, i + 1, paths.length())
        }
        return mutationResult(applied, failures)
    }

    private fun markTransferStopped(request: JSONObject) {
        transferCancels.computeIfAbsent(request.optString("transfer_id")) {
            AtomicBoolean()
        }.set(true)
    }

    private fun handleTransferCancel(request: JSONObject) {
        val transferId = request.optString("transfer_id")
        uploads.remove(transferId)?.let { upload ->
            runCatching { upload.handle.close() }
            runCatching { upload.temporary.delete() }
        }
        transferCancels.remove(transferId)
        send(JSONObject().put("type", "files.transfer.cancel.result")
            .put("request_id", request.optString("request_id"))
            .put("transfer_id", transferId).put("ok", true))
    }

    private fun handleDownload(request: JSONObject) {
        val transferId = request.optString("transfer_id", UUID.randomUUID().toString())
        val file = resolve(request.getString("path"), false)
        if (!file.isFile) throw IllegalArgumentException("download path is not a file")
        val offset = request.optLong("offset", 0).coerceIn(0, file.length())
        val cancelled = AtomicBoolean(false)
        transferCancels[transferId] = cancelled
        send(JSONObject().put("type", "files.download.ready")
            .put("request_id", request.optString("request_id")).put("transfer_id", transferId)
            .put("name", file.name).put("size", file.length()).put("offset", offset)
            .put("ok", true))
        RandomAccessFile(file, "r").use { input ->
            input.seek(offset)
            var position = offset
            val buffer = ByteArray(CHUNK_SIZE)
            while (!cancelled.get()) {
                val count = input.read(buffer)
                if (count < 0) break
                waitForBackpressure(cancelled)
                val payload = if (count == buffer.size) buffer else buffer.copyOf(count)
                if (!transport.sendBinary(binaryEnvelope(transferId, position, false, payload))) {
                    throw IllegalStateException("download transport queue is full")
                }
                position += count
            }
            if (!cancelled.get()) {
                transport.sendBinary(binaryEnvelope(transferId, position, true, ByteArray(0)))
                send(JSONObject().put("type", "files.download.complete")
                    .put("request_id", request.optString("request_id"))
                    .put("transfer_id", transferId).put("bytes", position).put("ok", true))
            }
        }
        transferCancels.remove(transferId)
    }

    private fun handleUploadStart(request: JSONObject) {
        requireO("upload")
        val transferId = request.getString("transfer_id")
        val destination = resolveDestination(request.getString("path"))
        val temporary = File(destination.parentFile,
            "." + destination.name + ".fleet-" + transferId + ".part")
        val handle = RandomAccessFile(temporary, "rw")
        val offset = min(request.optLong("offset", 0), handle.length())
        handle.seek(offset)
        uploads.put(transferId,
            Upload(destination, temporary, request.getLong("size"), handle, offset))?.let {
            runCatching { it.handle.close() }
        }
        send(JSONObject().put("type", "files.upload.ready")
            .put("request_id", request.optString("request_id")).put("transfer_id", transferId)
            .put("offset", offset).put("ok", true))
    }

    private fun handleUploadChunk(data: ByteArray) {
        val envelope = parseBinaryEnvelope(data)
        val upload = uploads[envelope.first.getString("transfer_id")] ?: return
        val expectedSHA = envelope.first.optString("sha256")
        if (expectedSHA.isNotEmpty() && !sha256(envelope.second).equals(expectedSHA, true)) {
            throw IllegalStateException("upload chunk integrity check failed")
        }
        synchronized(upload) {
            if (envelope.first.getLong("offset") != upload.offset) {
                throw IllegalStateException("upload chunk offset mismatch")
            }
            upload.handle.write(envelope.second)
            upload.offset += envelope.second.size
        }
    }

    private fun handleUploadFinish(request: JSONObject) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            throw IllegalStateException("upload requires Android 8 or newer")
        }
        val transferId = request.getString("transfer_id")
        val upload = uploads.remove(transferId) ?: throw IllegalStateException("upload is not active")
        upload.handle.fd.sync()
        upload.handle.close()
        if (upload.temporary.length() != upload.expectedSize) {
            upload.temporary.delete()
            throw IllegalStateException("upload size does not match")
        }
        val actualSHA = sha256(upload.temporary)
        val expectedSHA = request.optString("sha256")
        if (expectedSHA.isNotEmpty() && !actualSHA.equals(expectedSHA, true)) {
            upload.temporary.delete()
            throw IllegalStateException("upload integrity check failed")
        }
        Files.move(upload.temporary.toPath(), upload.destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE)
        invalidateCache()
        send(JSONObject().put("type", "files.upload.complete")
            .put("request_id", request.optString("request_id")).put("transfer_id", transferId)
            .put("sha256", actualSHA).put("ok", true))
    }

    private fun copyTree(source: Path, destination: Path) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            throw IllegalStateException("folder copy requires Android 8 or newer")
        }
        Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE
                Files.createDirectories(destination.resolve(source.relativize(dir)))
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!Files.isSymbolicLink(file)) {
                    Files.copy(file, destination.resolve(source.relativize(file)))
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun deleteTree(path: Path) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            throw IllegalStateException("folder deletion requires Android 8 or newer")
        }
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun requireO(operation: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            throw IllegalStateException("$operation requires Android 8 or newer")
        }
    }

    private fun resolve(rawPath: String, requireDirectory: Boolean): File {
        val file = File(rawPath).canonicalFile
        if (!isAllowed(file)) throw SecurityException("path is outside permitted storage")
        // Fail closed on API 24/25 rather than skipping the symlink check.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            throw IllegalStateException("file access requires Android 8 or newer")
        }
        if (Files.isSymbolicLink(file.toPath())) throw SecurityException("symbolic links are inaccessible")
        if (!file.exists()) throw java.io.FileNotFoundException("path does not exist")
        if (!file.canRead()) throw SecurityException("Android has not granted access to this path")
        if (requireDirectory && !file.isDirectory) throw IllegalArgumentException("path is not a folder")
        return file
    }

    private fun resolveDestination(rawPath: String): File {
        val file = File(rawPath).canonicalFile
        if (!isAllowed(file)) throw SecurityException("destination is outside permitted storage")
        val parent = file.parentFile ?: throw IllegalArgumentException("destination has no parent")
        if (!parent.exists() || !parent.canWrite()) {
            throw SecurityException("Android has not granted write access to the destination")
        }
        if (file.exists()) throw IllegalStateException("destination already exists")
        return file
    }

    private fun isAllowed(file: File): Boolean = roots.any { root ->
        file == root || file.path.startsWith(root.path + File.separator)
    }

    private fun safeName(name: String): String {
        if (name.isBlank() || name == "." || name == ".." ||
            name.contains('/') || name.contains('\\') || name.indexOf('\u0000') >= 0) {
            throw IllegalArgumentException("invalid file name")
        }
        return name
    }

    private fun binaryEnvelope(
        transferId: String, offset: Long, eof: Boolean, payload: ByteArray,
    ): ByteArray {
        val header = JSONObject().put("type", "files.transfer.chunk")
            .put("transfer_id", transferId).put("offset", offset).put("eof", eof)
            .toString().toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(4 + header.size + payload.size)
            .order(ByteOrder.BIG_ENDIAN).putInt(header.size).put(header).put(payload).array()
    }

    private fun parseBinaryEnvelope(data: ByteArray): Pair<JSONObject, ByteArray> {
        if (data.size < 4) throw IllegalArgumentException("transfer chunk is truncated")
        val size = ByteBuffer.wrap(data, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        if (size <= 0 || size > 16 * 1024 || data.size < 4 + size) {
            throw IllegalArgumentException("transfer chunk header is invalid")
        }
        return JSONObject(String(data, 4, size, Charsets.UTF_8)) to
            data.copyOfRange(4 + size, data.size)
    }

    private fun waitForBackpressure(cancelled: AtomicBoolean) {
        while (!cancelled.get() && transport.queuedBytes() > MAX_QUEUED_BYTES) Thread.sleep(10)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun encodeCursor(cursor: Cursor): String = Base64.encodeToString(
        JSONObject().put("snapshot", cursor.snapshot).put("key", cursor.key)
            .put("name", cursor.name).toString().toByteArray(),
        Base64.URL_SAFE or Base64.NO_WRAP,
    )

    private fun decodeCursor(encoded: String): Cursor? {
        if (encoded.isBlank()) return null
        val json = JSONObject(String(Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)))
        return Cursor(json.getLong("snapshot"), json.getString("key"), json.getString("name"))
    }

    private fun sendProgress(request: JSONObject, completed: Int, total: Int) {
        send(JSONObject().put("type", "files.operation.progress")
            .put("request_id", request.optString("request_id"))
            .put("completed", completed).put("total", total))
    }

    /**
     * Records that a mutation happened and describes what it did.
     *
     * The cache is invalidated unconditionally, including on partial failure: a
     * batch that moved nineteen of twenty files still changed the directory, and
     * serving a cached listing afterwards would show the old shape of it.
     */
    private fun mutationResult(applied: Int = 1, failures: JSONArray = JSONArray()): JSONObject {
        invalidateCache()
        return JSONObject().put("applied", applied).put("failed", failures)
    }

    private fun invalidateCache() {
        synchronized(pageCache) { pageCache.clear() }
        directoryIndex.invalidate()
    }

    private fun sendError(requestId: String, message: String) {
        send(FileLiveResponse.error(requestId, message))
    }

    private fun send(json: JSONObject) {
        if (!transport.sendText(json.toString())) Log.w(TAG, "file response dropped")
    }

    private fun publicError(error: Throwable): String = when (error) {
        is SecurityException -> error.message ?: "permission denied"
        is java.io.FileNotFoundException -> error.message ?: "path not found"
        is IllegalArgumentException, is IllegalStateException ->
            error.message ?: "file operation failed"
        else -> {
            Log.w(TAG, "file operation failed", error)
            "file operation failed"
        }
    }
}
