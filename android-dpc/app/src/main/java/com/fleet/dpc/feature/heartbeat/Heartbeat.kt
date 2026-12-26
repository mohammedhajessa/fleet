package com.fleet.dpc.feature.heartbeat

import android.content.Context
import android.content.Intent
import android.util.Log
import com.fleet.dpc.BuildConfig
import com.fleet.dpc.core.network.AndroidDeviceRequestKey
import com.fleet.dpc.core.network.DpcApi
import com.fleet.dpc.core.network.HeartbeatHttp
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.devicepolicy.OwnerUserRestrictions
import com.fleet.dpc.feature.enrollment.EnrollmentWorker
import com.fleet.dpc.feature.enrollment.RoutineKeyRotation
import com.fleet.dpc.feature.heartbeat.HeartbeatRequest
import com.fleet.dpc.feature.notifications.NotificationMonitor
import com.fleet.dpc.feature.notifications.applyNotificationAcks
import com.fleet.dpc.feature.notifications.buildNotificationBatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * One heartbeat request/response cycle, independent of how it is triggered.
 *
 * The cycle previously lived in [HeartbeatService], so reporting required
 * starting that service. Android refuses to start a foreground service from a
 * background broadcast, so the only supported path worked only while the app was
 * open. Extracting the cycle lets the alarm watchdog report without a service and
 * lets the long-running service reuse the same code.
 */
object Heartbeat {

    private const val TAG = "FleetDpc"
    private val inventoryReporter = InventoryDeltaReporter(initialPhase = kotlin.random.Random.nextDouble())
    private val rotationHttp by lazy {
        HeartbeatHttp(HeartbeatHttp().client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build())
    }

    /** Whether the most recent [runOnce] call reached successful result handling. */
    @Volatile
    internal var lastAttemptSucceeded = true
        private set

    /** No network I/O: local enforcement and inventory change detection stay at five seconds. */
    internal fun localChanges(context: Context): Boolean {
        OwnerUserRestrictions.enforce(context)
        com.fleet.dpc.feature.devicepolicy.AndroidKiosk.recover(context)
        return inventoryReporter.hasChanges(JSONObject()
            .put("hardware_info", EnrollmentWorker.buildHardwareInfo(context))
            .put("os_info", EnrollmentWorker.buildOsInfo(context))
            .put("app_inventory", EnrollmentWorker.buildAppInventory(context)))
    }

    /** True when the saved server and device identity have a configured authentication mode. */
    fun configured(context: Context): Boolean =
        DpcConfig.serverUrl(context) != null &&
            DpcConfig.deviceIdentifier(context) != null &&
            (DpcConfig.requestSigningBinding(context) != null || DpcConfig.secret(context) != null)

    @Synchronized
    internal fun rotateReportingKey(context: Context) {
        val binding = checkNotNull(DpcConfig.endpointBinding(context)) { "No confirmed reporting key" }
        RoutineKeyRotation(DpcConfig.keyRotationStore(context, binding),
            AndroidDeviceRequestKey::open, AndroidDeviceRequestKey::load, rotationHttp).rotate(binding)
        WakeSignals.request()
    }

    /**
     * Runs up to [maxCycles] heartbeat cycles while enrolled. Stops early after
     * a failed attempt or when there is no work and inventory needs no resync.
     *
     * Several cycles are needed after a command changes the device: the server's
     * inventory and everything Fleet derives from it must converge, and only a
     * later cycle reports the changed state. The loop is bounded so it cannot run
     * away on a device that is failing every command.
     *
     * @return the total number of commands executed.
     */
    fun runCycles(context: Context, maxCycles: Int = 3): Int {
        var cycles = 0
        var executed = 0
        while (DpcConfig.isEnrolled(context) && cycles < maxCycles) {
            val run = runOnce(context)
            executed += run
            if (!lastAttemptSucceeded) break
            if (run == 0 && !inventoryReporter.needsResync()) break
            cycles++
        }
        return executed
    }

    /** Runs one heartbeat request/response cycle and returns the number of commands executed. */
    @Synchronized
    fun runOnce(context: Context): Int {
        lastAttemptSucceeded = false
        if (DpcConfig.keyRecoveryInProgress(context)) return 0
        val deviceId = DpcConfig.deviceIdentifier(context) ?: return 0

        // Local owner policy must stay enforced even while Fleet is unreachable.
        OwnerUserRestrictions.enforce(context)
        com.fleet.dpc.feature.devicepolicy.AndroidKiosk.recover(context)

        if (DpcConfig.rotationNeedsResume(context) && runCatching { rotateReportingKey(context) }.isFailure) {
            DpcConfig.recordHeartbeatFailure(context, "Reporting key rotation is pending")
            return 0
        }
        val serverUrl = DpcConfig.serverUrl(context) ?: return 0
        val signingBinding = DpcConfig.requestSigningBinding(context)
        val secret = if (signingBinding == null) DpcConfig.secret(context) ?: return 0 else null
        val wireDeviceId = if (signingBinding == null) deviceId else null

        try {
            val signer = signingBinding?.let(AndroidDeviceRequestKey::load)
            // The watchdog can run a cycle while the foreground timer is
            // suppressed. Recover local schedule state before any network wait.
            runCatching { com.fleet.dpc.feature.configuration.ProfileScheduleRuntime.tick(context) }
                .onFailure { Log.w(TAG, "Local schedule recovery unavailable (${it.javaClass.simpleName})") }
            val body = HeartbeatRequest.build(
                wireDeviceId, secret, BuildConfig.VERSION_NAME,
                osInfo = { EnrollmentWorker.buildOsInfo(context) },
                hardwareInfo = { EnrollmentWorker.buildHardwareInfo(context) },
                appInventory = { EnrollmentWorker.buildAppInventory(context) },
                capabilities = { EnrollmentWorker.buildCapabilities(context).put("kiosk_state",
                    com.fleet.dpc.feature.devicepolicy.AndroidKiosk.report(context)) },
                // Peek, do not consume: a lost response must resend notifications.
                notifications = { buildNotificationBatch(NotificationMonitor.queue) },
                appliedProfileChecksum = CommandExecutor.reportedPolicyChecksum(context),
                readBackProfileChecksum = CommandExecutor.reportedReadBackPolicyChecksum(context),
            )
            val prepared = inventoryReporter.prepare(
                InventoryDeltaReporter.identity(
                    serverUrl,
                    deviceId,
                    DpcConfig.enrollmentIdentity(context) ?: signingBinding ?: checkNotNull(secret),
                ),
                body, android.os.SystemClock.elapsedRealtime(),
            )
            val scheduleNonce = java.util.UUID.randomUUID().toString().replace("-", "")
            prepared.body.put("profile_schedule_protocol", 1).put("profile_schedule_nonce", scheduleNonce)
            if (DpcConfig.keyRecoveryInProgress(context)) return 0
            val splitInventoryKeys = listOf("hardware_info", "os_info", "app_inventory")
            val hasInventorySections = splitInventoryKeys.any { prepared.body.has(it) }
            val heartbeatBody = if (signer != null) {
                JSONObject(prepared.body.toString()).apply {
                    for (k in splitInventoryKeys) remove(k)
                    remove("inventory_reporting_version")
                    remove("inventory_baseline")
                    put("split_protocol", 1)
                }
            } else {
                prepared.body
            }
            val scheduleStarted = android.os.SystemClock.elapsedRealtime()
            val resp = DpcApi.post(serverUrl, "/api/v1/fleet/android_dpc/heartbeat", heartbeatBody, signer)
            val scheduleReceived = android.os.SystemClock.elapsedRealtime()
            if (DpcConfig.keyRecoveryInProgress(context) || !DpcConfig.isEnrolled(context) || DpcConfig.serverUrl(context) != serverUrl ||
                DpcConfig.deviceIdentifier(context) != deviceId ||
                DpcConfig.requestSigningBinding(context) != signingBinding || DpcConfig.secret(context) != secret) return 0
            runCatching {
                com.fleet.dpc.feature.configuration.ProfileScheduleRuntime.receive(context, resp, scheduleNonce, scheduleStarted, scheduleReceived)
            }.onFailure {
                com.fleet.dpc.feature.configuration.ProfileScheduleRuntime.reject(context)
                Log.w(TAG, "Profile schedule rejected (${it.javaClass.simpleName}); unrelated reporting continues")
            }
            val appOutbox = CommandExecutor.appResultOutbox(context)
            if (signer != null && (hasInventorySections || inventoryReporter.needsResync())) {
                val invResp = postSplitInventory(serverUrl, prepared.body, splitInventoryKeys, signer)
                inventoryReporter.acknowledge(prepared, invResp, android.os.SystemClock.elapsedRealtime())
            } else {
                inventoryReporter.acknowledge(prepared, resp, android.os.SystemClock.elapsedRealtime())
            }
            DpcConfig.storeHeartbeatInterval(context, resp.optInt("heartbeat_interval_seconds", 900))
            // Every heartbeat carries the gateway URL, and the file channel is
            // opened from it here. The channel serves transfers only; browsing is
            // answered on this heartbeat, so it works whether or not the channel
            // is up.
            resp.optString("gateway_url").takeIf { it.isNotBlank() }?.let { gatewayUrl ->
                DpcConfig.storeGatewayUrl(context, gatewayUrl)
                CommandExecutor.ensureFileChannel(context, gatewayUrl)
            }
            // The server answered, so this device really is reporting. Recorded
            // after the request succeeds and never optimistically, because the app
            // uses this to decide whether it may still claim to be enrolled.
            DpcConfig.recordHeartbeatSuccess(context)

            // Applied before the command branch, and unconditionally. A heartbeat
            // that carries no commands is still a heartbeat that may have stored
            // notifications, and leaving them queued would resend them forever.
            val removed = applyNotificationAcks(NotificationMonitor.queue, resp)
            if (removed > 0) {
                Log.w(
                    TAG,
                    "the server acknowledged $removed notification(s); the queue now holds ${NotificationMonitor.queue.size()}",
                )
            }

            // File work, answered on this beat.
            //
            // This is the whole of the browsing path. The device is already
            // waking up on this timer, so a directory listing costs one beat and
            // nothing has to be held open between the device and Fleet -- which
            // is what made a streaming channel unusable here.
            val fileResults = CommandExecutor.executeFileRequests(context, resp.optJSONArray("file_requests"))

            val commands = if (signer != null && resp.optBoolean("has_pending_commands", false)) {
                fetchPendingCommands(serverUrl, resp, signer)
            } else {
                resp.optJSONArray("commands")
            }
            // Preserve immediate post-command inventory convergence, including
            // partial command failures and explicit inventory/refetch requests.
            if ((commands?.length() ?: 0) > 0) inventoryReporter.forceNextFull()
            return reportResults(
                commands, fileResults, wireDeviceId, secret,
                executeCommands = { CommandExecutor.execute(context, it) },
                postResults = { DpcApi.post(serverUrl, "/api/v1/fleet/android_dpc/results", it, signer) },
                onAcknowledgedWipe = { CommandExecutor.scheduleWipe(context) },
                pendingCommandResults = {
                    runCatching { appOutbox?.results() ?: JSONArray() }.getOrElse {
                        Log.w(TAG, "app result journal unavailable (${it.javaClass.simpleName}); reporting continues")
                        JSONArray()
                    }
                },
                onResultsAcknowledged = { results ->
                    runCatching { appOutbox?.acknowledge(results) }.onFailure {
                        Log.w(TAG, "app result acknowledgement retained for retry (${it.javaClass.simpleName})")
                    }
                },
            ).also { lastAttemptSucceeded = true }
        } catch (e: HttpError) {
            if (shouldAutoUnenroll(e, signed = signingBinding != null, recoveryInProgress = DpcConfig.keyRecoveryInProgress(context))) {
                Log.w(TAG, "host removed in Fleet (HTTP 401 host_revoked); clearing local enrollment automatically")
                runCatching { DpcConfig.clearEnrollment(context) }
                runCatching { CommandExecutor.stopFileChannel() }
                runCatching { notifyUnenrolled(context, e.code) }
                runCatching { HeartbeatScheduler.dispose(context) }
                return 0
            }
            // Bare HTTP status alone (proxy 401/403/404, clock skew, or transient
            // errors) is not an authenticated instruction to erase identity.
            Log.w(TAG, "heartbeat HTTP ${e.code}; identity retained, reporting will retry")
            val msg = e.message.orEmpty()
            if (msg.contains("clock", ignoreCase = true) || msg.contains("removed", ignoreCase = true)) {
                DpcConfig.recordHeartbeatFailure(context, msg)
            } else {
                DpcConfig.recordHeartbeatFailure(context, "Fleet replied HTTP ${e.code}")
            }
        } catch (e: Exception) {
            val reason = describe(e)
            Log.w(TAG, "heartbeat failed: $reason")
            DpcConfig.recordHeartbeatFailure(context, reason)
        }
        return 0
    }

    private fun postSplitInventory(
        serverUrl: String,
        preparedBody: JSONObject,
        inventoryKeys: List<String>,
        signer: com.fleet.dpc.core.network.DeviceRequestSigner,
    ): JSONObject {
        val inventoryBody = JSONObject().apply {
            for (k in inventoryKeys) {
                if (preparedBody.has(k)) put(k, preparedBody.get(k))
            }
            if (preparedBody.has("inventory_reporting_version")) {
                put("inventory_reporting_version", preparedBody.get("inventory_reporting_version"))
            }
            if (preparedBody.has("inventory_baseline")) {
                put("inventory_baseline", preparedBody.get("inventory_baseline"))
            }
        }
        return try {
            DpcApi.post(serverUrl, HeartbeatHttp.INVENTORY, inventoryBody, signer)
        } catch (e: HttpError) {
            if (e.code == 404 || e.code == 405) {
                DpcApi.post(serverUrl, "/api/v1/fleet/android_dpc/heartbeat", preparedBody, signer)
            } else {
                throw e
            }
        }
    }

    private fun fetchPendingCommands(
        serverUrl: String,
        heartbeatResp: JSONObject,
        signer: com.fleet.dpc.core.network.DeviceRequestSigner,
    ): JSONArray? = try {
        DpcApi.getSigned(serverUrl, HeartbeatHttp.COMMANDS_PENDING, signer).optJSONArray("commands")
    } catch (e: HttpError) {
        if (e.code == 404 || e.code == 405) heartbeatResp.optJSONArray("commands") else throw e
    }

    /**
     * Executes commands, sends a combined result payload, and handles acknowledgments.
     * The caller supplies the Android and HTTP actions. A failed POST must not
     * acknowledge pending results or trigger a wipe.
     */
    internal fun reportResults(
        commands: JSONArray?,
        fileResults: JSONArray,
        deviceId: String?,
        secret: String?,
        executeCommands: (JSONArray) -> JSONObject,
        postResults: (JSONObject) -> Unit,
        onAcknowledgedWipe: () -> Unit,
        pendingCommandResults: () -> JSONArray = { JSONArray() },
        onResultsAcknowledged: (JSONArray) -> Unit = {},
    ): Int {
        val commandResults =
            if (commands != null && commands.length() > 0) executeCommands(commands)
            else null
        val pending = pendingCommandResults()
        val deferredOnly = commands != null && commands.length() > 0 && (0 until commands.length()).all {
            com.fleet.dpc.feature.appmanagement.AppOperationQueue.handles(commands.optJSONObject(it)?.optString("command_type").orEmpty())
        }
        val allResults = JSONArray()
        val immediateResults = commandResults?.optJSONArray("results")
        val immediate = immediateResults ?: JSONArray()
        for (batch in listOf(immediate, pending)) for (i in 0 until batch.length()) allResults.put(batch.get(i))

        // Dispatch can fail before this shared POST. Once the request reaches Fleet,
        // the server records file answers before validating command results so it
        // retains completed file work even if command result validation fails.
        if (allResults.length() > 0 || (commandResults != null && !deferredOnly) || fileResults.length() > 0) {
            val resultBody = JSONObject().apply {
                put("device_identifier", deviceId)
                put("secret", secret)
                if (immediateResults != null || pending.length() > 0) put("results", allResults)
                if (fileResults.length() > 0) put("file_results", fileResults)
            }
            postResults(resultBody)
            onResultsAcknowledged(pending)
        }

        if (commands != null && commandResults != null &&
            hasAcknowledgedWipe(commands, commandResults.optJSONArray("results"))) {
            onAcknowledgedWipe()
        }

        // File answers count as work done so a pending browse gets the fast drain tick.
        // In-flight app redeliveries are not completed work and must not cause busy polling.
        return if (deferredOnly && immediate.length() == 0 && pending.length() == 0)
            fileResults.length() else (commands?.length() ?: 0) + pending.length() + fileResults.length()
    }

    /**
     * Turns a failure into something worth showing on a tablet screen.
     *
     * Only the exception type, never its message: a message from an HTTP client
     * routinely embeds the full request URL, and the request URL carries whatever
     * credentials the URL scheme holds. A bare type name is enough to tell a
     * timeout from a refused connection from a bad hostname.
     */
    private fun describe(error: Throwable): String = when (error) {
        is java.net.SocketTimeoutException -> "the connection to Fleet timed out"
        is java.net.UnknownHostException -> "the Fleet server address could not be resolved"
        is java.net.ConnectException -> "Fleet refused the connection"
        is javax.net.ssl.SSLException -> "the secure connection to Fleet could not be established"
        else -> error.javaClass.simpleName
    }

    /**
     * Tells the app that the server no longer accepts this device, so the screen
     * can return to the enrollment form immediately.
     *
     * Without this the state change is invisible until the activity happens to be
     * resumed: the clear happens on the heartbeat executor, while the UI only
     * re-rendered in onResume. An administrator watching an already-open app would
     * be told the device is still connected after Fleet had deleted it.
     */
    internal fun shouldAutoUnenroll(
        error: HttpError,
        signed: Boolean,
        recoveryInProgress: Boolean,
    ): Boolean = signed && !recoveryInProgress && error.code == 401 && error.errorCode == "host_revoked"

    fun notifyUnenrolled(context: Context, httpCode: Int) {
        context.sendBroadcast(
            Intent(ACTION_UNENROLLED)
                .setPackage(context.packageName)
                .putExtra(EXTRA_HTTP_CODE, httpCode),
        )
    }

    private fun hasAcknowledgedWipe(commands: org.json.JSONArray, results: org.json.JSONArray?): Boolean {
        if (results == null) return false
        val acknowledged = mutableSetOf<String>()
        for (i in 0 until results.length()) {
            val result = results.optJSONObject(i) ?: continue
            if (result.optString("status") == "acknowledged") {
                acknowledged.add(result.optString("command_uuid"))
            }
        }
        for (i in 0 until commands.length()) {
            val command = commands.optJSONObject(i) ?: continue
            if (
                command.optString("command_type") == "wipe" &&
                    command.optString("command_uuid") in acknowledged
            ) return true
        }
        return false
    }

    /** Broadcast sent when the server stops recognizing this device. */
    const val ACTION_UNENROLLED = "com.fleet.dpc.action.UNENROLLED"

    /** The HTTP status that caused the un-enrollment, for the status line. */
    const val EXTRA_HTTP_CODE = "http_code"
}
