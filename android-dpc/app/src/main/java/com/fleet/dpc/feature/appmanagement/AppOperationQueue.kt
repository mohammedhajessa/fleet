package com.fleet.dpc.feature.appmanagement

import com.fleet.dpc.core.network.ApkDownloadFailure
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executor
import org.json.JSONArray
import org.json.JSONObject

/** Private, enrollment-scoped journal. Pending work is never a successful command result. */
internal class AppOperationQueue(
    private val directory: File,
    private val executor: Executor,
    private val execute: (String, JSONObject, String) -> Unit,
    private val completed: () -> Unit = {},
    private val current: () -> Boolean = { true },
) {
    private val scheduled = mutableSetOf<String>()

    companion object {
        const val MAX_PENDING = 16
        private const val MAX_REPORTED = 128
        fun handles(type: String) = type in setOf("install_app", "update_app", "uninstall_app")
        fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

        private fun canonical(value: Any?): String = when (value) {
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(value.get(it))
            }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            null, JSONObject.NULL -> "null"
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
    }

    private fun records(): List<File> {
        check(directory.isDirectory || directory.mkdirs()) { "App job journal is unavailable" }
        return directory.listFiles()?.filter { it.isFile && it.name.matches(Regex("[a-f0-9]{64}\\.json")) }
            ?.sortedBy { read(it).optLong("sequence", 0) }
            ?: error("App job journal cannot be read")
    }

    private fun read(file: File): JSONObject {
        check(file.length() <= 128 * 1024) { "App job journal record is too large" }
        return JSONObject(file.readText())
    }

    private fun save(file: File, record: JSONObject) {
        val temporary = File(directory, file.name + ".tmp")
        FileOutputStream(temporary).use { output ->
            temporary.setReadable(false, false); temporary.setWritable(false, false)
            temporary.setReadable(true, true); temporary.setWritable(true, true)
            output.write(record.toString().toByteArray())
            output.fd.sync()
        }
        check(temporary.renameTo(file)) { "App job journal commit failed" }
    }

    @Synchronized fun submit(type: String, payload: JSONObject, uuid: String) {
        check(current()) { "App job belongs to an old enrollment" }
        require(handles(type) && uuid.isNotBlank() && uuid.length <= 128) { "Invalid app operation" }
        require(payload.toString().toByteArray().size <= 64 * 1024) { "App operation payload is too large" }
        val files = records()
        val file = File(directory, hash(uuid) + ".json")
        val fingerprint = hash(type + ":" + canonical(payload))
        if (file.exists()) {
            val previous = read(file)
            check(previous.getString("fingerprint") == fingerprint) { "App command UUID reused with different input" }
        } else {
            check(files.count { !read(it).optBoolean("reported") } < MAX_PENDING) { "App operation queue is full; retry later" }
            save(file, JSONObject().put("uuid", uuid).put("type", type).put("payload", payload)
                .put("fingerprint", fingerprint).put("reported", false)
                .put("sequence", (files.maxOfOrNull { read(it).optLong("sequence", 0) } ?: 0) + 1))
        }
        // Admission is durable. A journal/scheduler fault after this point must
        // not return a terminal error while the saved job could still execute.
        runCatching { resume() }
    }

    /** Called only after an authenticated heartbeat; also resumes jobs after process replacement. */
    @Synchronized fun resume() {
        if (!current()) return
        val files = records()
        for (file in files) {
            val record = read(file)
            if (record.has("result") || !scheduled.add(file.name)) continue
            try {
                executor.execute { run(file) }
            } catch (error: Exception) {
                scheduled.remove(file.name)
                save(file, record.put("result", JSONObject().put("command_uuid", record.getString("uuid"))
                    .put("status", "error").put("error_code", "AppWorkerUnavailable")
                    .put("error_message", "App worker could not start; retry the command")))
                completed()
            }
        }
        files.filter { read(it).optBoolean("reported") }.dropLast(MAX_REPORTED).forEach {
            check(it.delete()) { "Could not prune acknowledged app result" }
        }
    }

    private fun run(file: File) {
        try {
            if (!current()) return
            val record = synchronized(this) { read(file) }
            val result = JSONObject().put("command_uuid", record.getString("uuid"))
            try {
                execute(record.getString("type"), record.getJSONObject("payload"), record.getString("uuid"))
                result.put("status", "acknowledged")
            } catch (error: Exception) {
                // A networking exception can contain an authenticated URL. Never echo it.
                result.put("status", "error").put("error_code", error.javaClass.simpleName)
                    .put("error_message", if (error is AppOperationFailure || error is ApkDownloadFailure) error.message else
                        "App operation failed (${error.javaClass.simpleName}); check storage, connectivity and Android install policy")
            }
            synchronized(this) {
                if (current()) save(file, record.put("result", result))
            }
            completed()
        } finally {
            synchronized(this) { scheduled.remove(file.name) }
        }
    }

    @Synchronized fun results(): JSONArray {
        if (!current()) return JSONArray()
        resume()
        val output = JSONArray()
        for (file in records()) {
            val record = read(file)
            if (!record.optBoolean("reported") && record.has("result")) output.put(record.getJSONObject("result"))
        }
        return output
    }

    @Synchronized fun acknowledge(results: JSONArray) {
        if (!current()) return
        for (i in 0 until results.length()) {
            val result = results.getJSONObject(i)
            val file = File(directory, hash(result.optString("command_uuid")) + ".json")
            if (!file.isFile) continue
            val record = read(file)
            if (record.has("result") && canonical(record.getJSONObject("result")) == canonical(result)) {
                // Retain a bounded tombstone: stale server redelivery must not reinstall.
                record.remove("payload")
                save(file, record.put("reported", true))
            }
        }
    }
}

/** Only explicit credential-free messages may be sent to Fleet as install errors. */
internal class AppOperationFailure(message: String) : IllegalStateException(message)
