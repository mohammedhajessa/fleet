package com.fleet.dpc.runtime

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.fleet.dpc.core.network.RemoteTransport
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.filemanagement.FileSessionManager
import com.fleet.dpc.feature.remotecontrol.CaptureProvider
import com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService
import com.fleet.dpc.feature.remotecontrol.RemoteSessionManager
import com.fleet.dpc.feature.remotecontrol.RemoteSessionQuality
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Framework instrumentation runner that uses no third-party test library and no production test
 * hooks.
 *
 * Run only on a disposable, authorized device. `ReadOnlySnapshotInstrumentation` supports older
 * APKs. This runner never changes the target app's preferences and never invokes a destructive DPM
 * command.
 */
class RuntimeCompatibilityInstrumentation : Instrumentation() {
    private lateinit var options: Bundle
    private var passed = 0
    private var failed = 0

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        options = arguments
        start()
    }

    /**
     * Runs the case group selected by the `mode` argument (`all`, `dispatch`, or `sessions`).
     *
     * An unsupported mode reports an error and finishes with `RESULT_CANCELED`; otherwise the run
     * finishes with `RESULT_OK` only when no case failed.
     */
    override fun onStart() {
        val mode = options.getString("mode") ?: "all"
        when (mode) {
            "all", "dispatch", "sessions" -> Unit
            else -> {
                report("mode", IllegalArgumentException("unsupported mode: $mode"))
                finish(Activity.RESULT_CANCELED, Bundle().apply { putString("summary", "invalid mode") })
                return
            }
        }
        if (mode == "all" || mode == "dispatch") {
            runCase("dispatcher_order_routing_and_ack") { dispatcherOrderAndRouting() }
            runCase("dispatcher_error_and_bad_payload") { dispatcherErrorAndBadPayload() }
            runCase("facade_inventory_and_legacy_fallback") { facadeInventoryAndLegacyFallback() }
            runCase("facade_preserves_session_owners") { facadePreservesSessionOwners() }
        }
        if (mode == "all" || mode == "sessions") {
            runCase("isolated_file_session_reconnect_cleanup") { isolatedFileSession() }
            runCase("isolated_screen_stop_does_not_close_file_session") { isolatedSessionOwnership() }
            runCase("isolated_remote_retries_are_capped") { isolatedRemoteRetryCap() }
        }
        finish(if (failed == 0) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("summary", "passed=$passed failed=$failed")
        })
    }

    /** Runs one named case, updates the pass/fail counters, and reports its outcome. */
    private fun runCase(name: String, check: () -> Unit) {
        try {
            check()
            passed++
            sendStatus(1, Bundle().apply { putString("case", name); putString("outcome", "PASS") })
        } catch (e: Throwable) {
            failed++
            report(name, e)
        }
    }

    /**
     * Reports a failure by case name and exception class.
     *
     * Do not write `Throwable.message` or the stack trace to adb output: transport errors can
     * contain tokens.
     */
    private fun report(name: String, error: Throwable) {
        sendStatus(2, Bundle().apply {
            putString("case", name)
            putString("outcome", "FAIL")
            putString("failure_type", error.javaClass.simpleName)
        })
    }

    /**
     * Builds a command envelope with `command_uuid`, `command_type`, and an optional `payload`.
     */
    private fun command(uuid: String, type: String, payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    /** Fails the current case unless `expected` equals `actual`. */
    private fun requireEqual(expected: Any?, actual: Any?) {
        check(expected == actual)
    }

    /**
     * Verifies ordered routing of legacy commands, an acknowledgment for every command, and the
     * absence of local UUID deduplication.
     */
    private fun dispatcherOrderAndRouting() {
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { type, payload, uuid ->
            calls.add("$uuid:$type:${payload.optInt("number")}")
        }
        val results = dispatcher.execute(JSONArray()
            .put(false).put(command("first", "inventory"))
            .put(command("same", "legacy", JSONObject().put("number", 1)))
            .put(command("same", "legacy", "{\"number\":2}"))
            .put(command("last", "inventory"))).getJSONArray("results")
        requireEqual(listOf("same:legacy:1", "same:legacy:2"), calls)
        requireEqual(4, results.length())
        requireEqual(listOf("first", "same", "same", "last"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        for (index in 0 until results.length()) {
            val result = results.getJSONObject(index)
            requireEqual("acknowledged", result.getString("status"))
            check(!result.has("error_code") && !result.has("error_message"))
        }
        // The same dispatcher instance does not keep a local UUID deduplication cache.
        requireEqual("acknowledged", dispatcher.execute(JSONArray().put(command("same", "inventory")))
            .getJSONArray("results").getJSONObject(0).getString("status"))
    }

    /**
     * Verifies per-command error envelopes and that malformed JSON aborts the batch without a
     * result envelope.
     */
    private fun dispatcherErrorAndBadPayload() {
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { type, _, uuid ->
            calls.add(uuid)
            if (type == "bad") throw IllegalArgumentException("invalid")
            error("unsupported command type: $type")
        }
        val results = dispatcher.execute(JSONArray()
            .put(command("one", "bad"))
            .put(command("two", "unknown"))
            .put(command("three", "inventory"))).getJSONArray("results")
        requireEqual(listOf("one", "two"), calls)
        requireEqual("IllegalArgumentException", results.getJSONObject(0).getString("error_code"))
        requireEqual("invalid", results.getJSONObject(0).getString("error_message"))
        requireEqual("error", results.getJSONObject(1).getString("status"))
        requireEqual("IllegalStateException", results.getJSONObject(1).getString("error_code"))
        requireEqual("acknowledged", results.getJSONObject(2).getString("status"))
        try {
            dispatcher.execute(JSONArray().put(command("bad-payload", "inventory", "{invalid")))
            error("expected malformed JSON to abort")
        } catch (_: JSONException) {
            // Parsing runs before the handler's catch block; no result envelope is returned.
        }
    }

    /**
     * Verifies facade inventory responses, early rejection of a session command with missing
     * fields, unknown-command errors, and duplicate UUID acceptance.
     */
    private fun facadeInventoryAndLegacyFallback() {
        val results = CommandExecutor.execute(targetContext, JSONArray()
            .put(command("a", "inventory"))
            .put(command("b", "start_remote_session")) // No session fields, so it fails before any session mutation.
            .put(command("c", "no_such_command"))
            .put(command("a", "inventory"))).getJSONArray("results")
        requireEqual(4, results.length())
        requireEqual("acknowledged", results.getJSONObject(0).getString("status"))
        requireEqual("error", results.getJSONObject(1).getString("status"))
        requireEqual("IllegalStateException", results.getJSONObject(1).getString("error_code"))
        check(results.getJSONObject(1).getString("error_message")
            .startsWith("start_remote_session: missing"))
        requireEqual("error", results.getJSONObject(2).getString("status"))
        requireEqual("unsupported command type: no_such_command",
            results.getJSONObject(2).getString("error_message"))
        requireEqual("acknowledged", results.getJSONObject(3).getString("status"))
    }

    /**
     * Verifies that facade execution leaves the active file and remote session owners unchanged.
     */
    private fun facadePreservesSessionOwners() {
        val owner = CommandExecutor::class.java
        val file = owner.getDeclaredField("activeFileSession").apply { isAccessible = true }
        val remote = owner.getDeclaredField("activeRemoteSession").apply { isAccessible = true }
        val fileBefore = file.get(CommandExecutor)
        val remoteBefore = remote.get(CommandExecutor)
        val results = CommandExecutor.execute(targetContext, JSONArray()
            .put(command("inventory", "inventory"))
            .put(command("unknown", "no_such_command"))).getJSONArray("results")
        requireEqual("acknowledged", results.getJSONObject(0).getString("status"))
        requireEqual("error", results.getJSONObject(1).getString("status"))
        check(file.get(CommandExecutor) === fileBefore)
        check(remote.get(CommandExecutor) === remoteBefore)
        // This does not prove safety during a simultaneous heartbeat or session replacement.
    }

    /**
     * Test transport that records connection URLs, sent text frames, and disconnects, and validates
     * credentials on the extended `connect` overload.
     */
    private class RecordingTransport : RemoteTransport {
        @Volatile override var state = RemoteTransport.State.CONNECTING
        val connections = CopyOnWriteArrayList<String>()
        val sentTexts = CopyOnWriteArrayList<String>()
        @Volatile var disconnects = 0
        @Volatile var nextConnect = CountDownLatch(1)
        override fun connect(url: String, token: String, listener: RemoteTransport.Listener) {
            connections.add(url)
            nextConnect.countDown()
        }
        override fun connect(url: String, token: String, listener: RemoteTransport.Listener,
            extraQuery: Map<String, String>) {
            check(extraQuery["device_identifier"] == "test-device")
            check(token == "test-secret")
            connect(url, token, listener)
        }
        override fun sendBinary(data: ByteArray) = true
        override fun sendText(text: String): Boolean {
            sentTexts.add(text)
            return true
        }
        override fun disconnect() { disconnects++ }
    }

    /** Creates a `FileSessionManager` bound to the test app context and test credentials. */
    private fun newIsolatedFileSession(transport: RecordingTransport): FileSessionManager {
        // `context` belongs to `com.fleet.dpc.test`, not the installed `com.fleet.dpc` target.
        check(context.packageName != targetContext.packageName)
        DpcConfig.storeCredentials(context, "https://test.invalid", "device_owner", "test-device", "test-secret")
        return FileSessionManager(context, transport)
    }

    /**
     * Verifies file-session connect, reconnect after a close, and that `stop()` blocks further
     * reconnects.
     */
    private fun isolatedFileSession() {
        val transport = RecordingTransport()
        val manager = newIsolatedFileSession(transport)
        try {
            manager.start("wss://gateway.invalid")
            check(manager.isOpen("wss://gateway.invalid/"))
            requireEqual(1, transport.connections.size)
            requireEqual("wss://gateway.invalid/remote/ws/files/device", transport.connections[0])
            transport.nextConnect = CountDownLatch(1)
            manager.onClosed("simulated interruption")
            check(transport.nextConnect.await(4, TimeUnit.SECONDS))
            requireEqual(2, transport.connections.size)
        } finally {
            manager.stop()
        }
        check(!manager.isOpen("wss://gateway.invalid"))
        requireEqual(1, transport.disconnects)
        manager.onClosed("after stop")
        requireEqual(2, transport.connections.size)
    }

    /**
     * Verifies that stopping a remote screen session leaves an independent file session open and
     * that a cancelled reconnect does not reopen the stopped session.
     */
    private fun isolatedSessionOwnership() {
        val fileTransport = RecordingTransport()
        val screenTransport = RecordingTransport()
        val file = newIsolatedFileSession(fileTransport)
        // Never transition CONNECTED: this isolated test must not request a screenshot.
        val capture = CaptureProvider(FleetAccessibilityService(), RemoteSessionQuality.BALANCED)
        val screen = RemoteSessionManager(context, screenTransport, capture)
        try {
            file.start("wss://gateway.invalid")
            screen.start("test-session", "wss://screen.invalid", "test-session-token",
                RemoteSessionQuality.BALANCED)
            requireEqual(1, screenTransport.connections.size)
            screen.onClosed("gateway restart")
            screen.stop()
            check(file.isOpen("wss://gateway.invalid"))
            requireEqual(0, fileTransport.disconnects)
            requireEqual(1, screenTransport.disconnects)
            // The cancelled reconnect must not re-open a stopped remote session.
            Thread.sleep(RemoteSessionManager.INITIAL_RECONNECT_DELAY_MS + 300)
            requireEqual(1, screenTransport.connections.size)
        } finally {
            screen.stop()
            file.stop()
        }
    }

    private fun isolatedRemoteRetryCap() {
        val transport = RecordingTransport()
        val capture = CaptureProvider(FleetAccessibilityService(), RemoteSessionQuality.BALANCED)
        val screen = RemoteSessionManager(context, transport, capture)
        try {
            screen.start("test-session", "wss://screen.invalid", "test-session-token",
                RemoteSessionQuality.BALANCED)
            repeat(RemoteSessionManager.MAX_RECONNECT_ATTEMPTS + 1) {
                screen.onClosed("simulated gateway failure")
            }
            // The eleventh close stops the manager before any scheduled reconnect may run.
            requireEqual(1, transport.disconnects)
            check(transport.sentTexts.any { JSONObject(it).optString("type") == "error" &&
                JSONObject(it).optString("code") == "reconnect_failed" })
            Thread.sleep(RemoteSessionManager.INITIAL_RECONNECT_DELAY_MS + 300)
            requireEqual(1, transport.connections.size)
        } finally {
            screen.stop()
        }
    }

}
