package com.fleet.dpc.feature.commands

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import com.fleet.dpc.BuildConfig
import com.fleet.dpc.core.network.DpcApi
import com.fleet.dpc.core.network.WsClient
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.appmanagement.AppInstaller
import com.fleet.dpc.feature.appmanagement.AppOperationFailure
import com.fleet.dpc.feature.appmanagement.AppOperationQueue
import com.fleet.dpc.feature.commands.AndroidAppLauncher
import com.fleet.dpc.feature.commands.AndroidAppStateController
import com.fleet.dpc.feature.commands.AndroidAppSuspension
import com.fleet.dpc.feature.commands.AndroidNotificationDismissal
import com.fleet.dpc.feature.commands.AndroidSettingsNavigator
import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.commands.DismissNotificationCommandHandler
import com.fleet.dpc.feature.commands.LaunchAppCommandHandler
import com.fleet.dpc.feature.commands.SetAppEnabledCommandHandler
import com.fleet.dpc.feature.commands.SettingsCommandHandler
import com.fleet.dpc.feature.commands.SuspendAppCommandHandler
import com.fleet.dpc.feature.configuration.BrowserAppPolicySchema
import com.fleet.dpc.feature.configuration.ConfigApplier
import com.fleet.dpc.feature.configuration.ConfigUpdate
import com.fleet.dpc.feature.configuration.KeyguardFeatures
import com.fleet.dpc.feature.configuration.PolicySchema
import com.fleet.dpc.feature.configuration.ProfileApplicationResult
import com.fleet.dpc.feature.devicepolicy.AndroidApplicationPolicyPlatform
import com.fleet.dpc.feature.devicepolicy.AndroidProfilePasswordPlatform
import com.fleet.dpc.feature.devicepolicy.AndroidUsbPolicyPlatform
import com.fleet.dpc.feature.devicepolicy.DpmHiddenApi
import com.fleet.dpc.feature.devicepolicy.FleetDeviceAdminReceiver
import com.fleet.dpc.feature.devicepolicy.ManagedApplicationPolicies
import com.fleet.dpc.feature.devicepolicy.PasswordPolicy
import com.fleet.dpc.feature.devicepolicy.PasswordToken
import com.fleet.dpc.feature.devicepolicy.PolicyVerification
import com.fleet.dpc.feature.devicepolicy.ProfilePasswordRequirements
import com.fleet.dpc.feature.devicepolicy.ProfileRestrictions
import com.fleet.dpc.feature.devicepolicy.UsbPolicy
import com.fleet.dpc.feature.devicepolicy.adminComponent
import com.fleet.dpc.feature.enrollment.EnrollmentWorker
import com.fleet.dpc.feature.filemanagement.FileSessionManager
import com.fleet.dpc.feature.filemanagement.QueuedFileRequestBatch
import com.fleet.dpc.feature.heartbeat.HeartbeatAlarmReceiver
import com.fleet.dpc.feature.heartbeat.HeartbeatScheduler
import com.fleet.dpc.feature.notifications.NotificationDismissOutcome
import com.fleet.dpc.feature.notifications.NotificationMonitor
import com.fleet.dpc.feature.remotecontrol.CaptureProvider
import com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService
import com.fleet.dpc.feature.remotecontrol.KeyguardDismissActivity
import com.fleet.dpc.feature.remotecontrol.RemoteSessionManager
import com.fleet.dpc.feature.remotecontrol.RemoteSessionQuality
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** Dispatches Fleet commands and owns their app-operation queue and device sessions. */
object CommandExecutor {
    private const val TAG = "CommandExecutor"
    private const val EMPTY_POLICY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    /** Heartbeat reports only checksums whose DPM values still match the saved profile. */
    fun reportedPolicyChecksum(context: Context): String {
        val checksum = DpcConfig.appliedConfigChecksum(context) ?: return ""
        val raw = DpcConfig.appliedConfigProfile(context)
            ?: return if (checksum == EMPTY_POLICY_SHA256) checksum else ""
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            PolicyVerification.verify(dpm, adminComponent(context), JSONObject(raw),
                context.getSystemService(Context.USER_SERVICE) as UserManager,
                ManagedApplicationPolicies(AndroidApplicationPolicyPlatform(context, dpm, adminComponent(context))),
                { (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).lockTaskModeState },
                kioskVerification = { com.fleet.dpc.feature.devicepolicy.AndroidKiosk.matches(context, it) })
            checksum
        } catch (_: Exception) {
            Log.w(TAG, "stored policy no longer matches DPM read-back; requesting repair")
            ""
        }
    }

    /** Separate from verified policy checksum: certifies only current Android read-back. */
    fun reportedReadBackPolicyChecksum(context: Context): String? {
        val checksum = DpcConfig.readBackConfigChecksum(context) ?: return null
        return try {
            val raw = DpcConfig.appliedConfigProfile(context) ?: return ""
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            PolicyVerification.verify(
                dpm,
                adminComponent(context),
                JSONObject(raw),
                context.getSystemService(Context.USER_SERVICE) as UserManager,
                ManagedApplicationPolicies(AndroidApplicationPolicyPlatform(context, dpm, adminComponent(context))),
                { (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).lockTaskModeState },
                true,
                kioskVerification = { com.fleet.dpc.feature.devicepolicy.AndroidKiosk.matches(context, it) },
            )
            checksum
        } catch (_: Exception) {
            ""
        }
    }

    private val installedStoreApps = ConcurrentHashMap<String, String>()

    /**
     * The currently active remote session manager, or null when no session is
     * running. Only one session may be active at a time (enforced by the
     * server's unique index, but the device also enforces it here).
     */
    @Volatile
    private var activeRemoteSession: RemoteSessionManager? = null


    @Volatile
    private var activeFileSession: FileSessionManager? = null

    /** The manager that answers [queued file requests][executeFileRequests]. */
    private var requestRunner: FileSessionManager? = null

    private val appExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val appOperationLock = Any()
    private var appQueueIdentity: String? = null
    private var appQueue: AppOperationQueue? = null

    private fun enrollmentIdentity(context: Context): String? {
        if (!DpcConfig.isEnrolled(context)) return null
        val server = DpcConfig.serverUrl(context) ?: return null
        val device = DpcConfig.deviceIdentifier(context) ?: return null
        val secret = DpcConfig.secret(context) ?: return null
        return AppOperationQueue.hash(JSONArray().put(server).put(device).put(secret).toString())
    }

    @Synchronized private fun appQueue(context: Context): AppOperationQueue? {
        val identity = enrollmentIdentity(context) ?: return null
        if (identity != appQueueIdentity) {
            val app = context.applicationContext
            appQueueIdentity = identity
            appQueue = AppOperationQueue(File(app.noBackupFilesDir, "app-jobs/$identity"), appExecutor,
                execute = { type, payload, uuid ->
                    check(enrollmentIdentity(app) == identity) { "Enrollment changed" }
                    val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    synchronized(appOperationLock) {
                        check(enrollmentIdentity(app) == identity) { "Enrollment changed" }
                        executeOne(app, dpm, adminComponent(app), type, payload, uuid)
                    }
                }, completed = { com.fleet.dpc.feature.heartbeat.WakeSignals.request() },
                current = { enrollmentIdentity(app) == identity })
        }
        return appQueue
    }

    /** Capture this enrollment's outbox; never acknowledge against a replacement identity. */
    internal fun appResultOutbox(context: Context): AppOperationQueue? = appQueue(context)

    fun execute(context: Context, commands: JSONArray): JSONObject {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = adminComponent(context)
        val handlers = SettingsCommandHandler(AndroidSettingsNavigator(context) {
            EnrollmentWorker.hasAllFilesAccess()
        }).handlers() +
            ("launch_app" to LaunchAppCommandHandler(
                { payload -> requirePackage(context, payload) },
                AndroidAppLauncher(context),
            )) + ("dismiss_notification" to DismissNotificationCommandHandler(AndroidNotificationDismissal(context))) +
            ("set_app_suspended" to SuspendAppCommandHandler(
                { checkOwner(dpm, admin) },
                { payload -> requirePackage(context, payload) },
                AndroidAppSuspension(context, dpm, admin),
            )) + ("set_app_enabled" to SetAppEnabledCommandHandler(
                { checkOwner(dpm, admin) },
                { payload -> requirePackage(context, payload) },
                AndroidAppStateController(context),
            ))
        return try {
            CommandDispatcher(handlers = handlers,
                applyProfile = { applyProfile(context, dpm, admin, it) },
                kiosk = { uuid, payload -> com.fleet.dpc.feature.devicepolicy.AndroidKiosk.command(context, uuid, payload) },
                defer = { type, payload, uuid ->
                    if (AppOperationQueue.handles(type)) {
                        checkNotNull(appQueue(context)) { "Device is not enrolled" }.submit(type, payload, uuid)
                        true
                    } else false
                }) { type, payload, uuid ->
                executeOne(context, dpm, admin, type, payload, uuid)
            }.execute(commands)
        } finally {
            // Profile application/removal and partial command failures cannot
            // relax the independent single-user Device Owner baseline.
            com.fleet.dpc.feature.devicepolicy.OwnerUserRestrictions.enforce(context)
        }
    }

    /**
     * A policy integer from the command payload, or null when the admin left it
     * out. Absent and explicitly-zero have to stay distinguishable: zero is a
     * real instruction ("no minimum digits") while absent means "leave the
     * device's setting alone".
     */
    private fun JSONObject.intOrNull(name: String): Int? =
        if (isNull(name)) null else optInt(name).takeIf { has(name) }

    internal fun commandPayload(command: JSONObject): JSONObject = CommandDispatcher.commandPayload(command)

    private fun executeOne(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        type: String,
        payload: JSONObject,
        commandUuid: String,
    ) {
        when (type) {
            "lock" -> {
                checkOwner(dpm, admin)
                dpm.lockNow()
            }

            "wipe" -> wipeDevice(context, dpm, admin, payload)

            "reboot" -> scheduleReboot(context, dpm, admin)

            "clear_passcode" -> clearPasscode(context, dpm, admin)

            "set_passcode" -> setPasscode(context, dpm, admin, payload)

            "change_passcode" -> changePasscode(context, dpm, admin, payload)

            "unlock_device" -> unlockDevice(context, dpm, admin)

            "install_app", "update_app" -> installApp(context, payload, commandUuid = commandUuid)

            "uninstall_app" -> uninstallApp(context, payload)

            "set_app_hidden" -> setAppHidden(context, dpm, admin, payload)

            "set_app_permission" -> setAppPermission(context, dpm, admin, payload)

            "set_permission_policy" -> setPermissionPolicy(context, dpm, admin, payload)

            "set_kiosk_mode" -> error("kiosk commands require the fenced dispatcher")

            "apply_profile" -> applyProfile(context, dpm, admin, payload)

            "start_remote_session" -> startRemoteSession(context, payload)

            "stop_remote_session" -> stopRemoteSession(context, payload)

            "config_update" -> applyConfigUpdate(context, payload)

            else -> error("unsupported command type: $type")
        }
    }

    // ////////////////////////////////////////////////////////////
    // Remote screen + remote control

    /**
     * Starts a remote session.
     *
     * Creates a [RemoteSessionManager], connects to the gateway, and starts
     * capturing. The session runs until [stopRemoteSession] is called or the
     * connection fails permanently.
     *
     * Only one session may be active at a time. If a session is already
     * running, it is stopped first.
     */
    private fun startRemoteSession(context: Context, payload: JSONObject) {
        val sessionUUID = payload.optString("session_uuid")
        val gatewayURL = payload.optString("gateway_url")
        val token = payload.optString("token")
        val qualityName = payload.optString("quality", "balanced")

        if (sessionUUID.isBlank() || gatewayURL.isBlank() || token.isBlank()) {
            error("start_remote_session: missing session_uuid, gateway_url, or token")
        }

        // Stop any existing session.
        stopRemoteSession(context, JSONObject())

        val quality = RemoteSessionQuality.fromName(qualityName)
        val service = FleetAccessibilityService.activeService.get()
        if (service == null) {
            error("accessibility service is not enabled")
        }

        val captureProvider = CaptureProvider(service, quality)
        val transport = WsClient()
        val manager = RemoteSessionManager(context, transport, captureProvider)

        activeRemoteSession = manager
        manager.start(sessionUUID, gatewayURL, token, quality)
        // The file channel is deliberately NOT started here.
        //
        // It used to be, which made file access exist only for as long as a
        // screen session did -- so the Files tab reported "device file channel
        // is not connected" whenever nobody happened to be watching. File
        // management is a standing responsibility of the agent, not a
        // side-effect of remote viewing, so it is started from the agent's own
        // lifecycle (see ensureFileChannel) instead.
    }

    /**
     * Opens the file channel if it is not already open.
     *
     * Called after every heartbeat, because that is when the agent learns the
     * gateway's URL and when it notices that address has moved. Safe to call
     * repeatedly: it does nothing if the channel is already running against the
     * same URL.
     */
    fun ensureFileChannel(context: Context, gatewayBaseURL: String?) {
        if (gatewayBaseURL.isNullOrBlank()) return
        val running = activeFileSession
        if (running != null && running.isOpen(gatewayBaseURL)) return
        // A stored URL that differs from the live one means the gateway moved
        // (a new tunnel, a new host). The old socket is dead by then, so drop
        // it rather than leaking it, and reconnect to the new address.
        activeFileSession?.stop()
        val manager = FileSessionManager(context, WsClient())
        activeFileSession = manager
        manager.start(gatewayBaseURL)
    }

    /**
     * Applies a signed configuration update delivered as a Fleet command.
     *
     * This is method A: the device is still reachable on its current server, so
     * the payload arrives over the heartbeat it is already using. It goes through
     * exactly the same verification and probe path as the deep link, because the
     * command channel is authenticated but not *authorized* to redirect a device
     * on its own -- a compromised or misconfigured Fleet server must not be able
     * to point devices anywhere it likes.
     *
     * Runs on the heartbeat's worker thread, so the blocking probe is fine here.
     */
    private fun applyConfigUpdate(context: Context, payload: JSONObject) {
        val payloadB64 = payload.optString("payload").trim()
        val sigB64 = payload.optString("sig").trim()
        if (payloadB64.isEmpty() || sigB64.isEmpty()) {
            error("config_update: missing payload or sig")
        }

        val prefs = context.getSharedPreferences("fleet_dpc", Context.MODE_PRIVATE)
        val validated = ConfigUpdate.parseAndValidate(
            payloadB64 = payloadB64,
            sigB64 = sigB64,
            publicKeyDerB64 = BuildConfig.CONFIG_UPDATE_PUBLIC_KEY,
            nowEpochSec = System.currentTimeMillis() / 1000L,
            currentOrg = null,
            seenNonces = DpcConfig.appliedConfigNonces(prefs),
            lastAppliedIat = DpcConfig.lastAppliedConfigIat(prefs),
            currentDeviceIdentifier = DpcConfig.deviceIdentifier(context),
        )

        when (val outcome = ConfigApplier.apply(context, validated) { applied ->
            applied.gatewayUrl?.let { ensureFileChannel(context, it) }
        }) {
            is ConfigApplier.Outcome.Applied ->
                Log.w(TAG, "config_update applied: server=${outcome.serverUrl}")
            ConfigApplier.Outcome.NoChange ->
                Log.i(TAG, "config_update named the current address; nothing to do")
            // Reported back to Fleet as a command error rather than swallowed: an
            // operator who sent the update needs to see that it did not take.
            is ConfigApplier.Outcome.Refused ->
                error("config_update refused: ${outcome.reason}")
        }
    }

    /**
     * Answers the file requests Fleet handed over on this heartbeat.
     *
     * Held apart from the live file channel on purpose: browsing is request and
     * response, so this agent does not need a WebSocket to be able to list a
     * directory. The channel remains only for transfers, which are Phase 2.
     *
     * Reuses one FileSessionManager across calls. Constructing one per heartbeat
     * would open a new SQLite handle each time and never close the old ones --
     * the device's file index is long-lived state, not per-request scratch.
     */
    fun executeFileRequests(context: Context, requests: JSONArray?): JSONArray {
        if (requests == null || requests.length() == 0) return JSONArray()

        val runner = requestRunner ?: FileSessionManager(context.applicationContext, WsClient())
            .also { requestRunner = it }
        return QueuedFileRequestBatch.execute(requests, runner::executeFileRequest)
    }

    /** Stops the file channel. Only used when the agent itself is shutting down. */
    fun stopFileChannel() {
        activeFileSession?.stop()
        activeFileSession = null
    }

    /**
     * Stops the active remote session.
     *
     * Disconnects the transport, stops the capture loop, and releases all
     * resources. When no session is running, this is a no-op.
     */
    private fun stopRemoteSession(context: Context, payload: JSONObject) {
        activeRemoteSession?.stop()
        activeRemoteSession = null
        // The file channel is intentionally left running.
        //
        // Ending somebody's remote view must not end the device's ability to be
        // managed over files -- that is the whole point of moving it out of the
        // session lifecycle. It is torn down by stopFileChannel() when the agent
        // itself goes away, and reconnected by ensureFileChannel().
    }

    /**
     * Clears the device's screen lock.
     *
     * Fleet's "clear passcode" means the credential goes away, not that the
     * password *requirements* get relaxed. The previous implementation only
     * called setPasswordQuality and setPasswordMinimumLength, which change what
     * a future password must look like and leave an existing PIN or pattern
     * exactly where it was — and because the DPC never declared the
     * limit-password policy, even those two calls were rejected, so the command
     * failed with a SecurityException instead of clearing anything.
     *
     * The token is created once at enrollment and kept in the keystore (see
     * [PasswordToken]) rather than generated per command, because a fresh token
     * disarms the one Android has and that is what stops a sequence of commands
     * from ever getting past the "user must confirm" gate.
     */
    /**
     * Performs a factory reset.
     *
     * This is the one genuinely destructive command in the set, so it is scoped
     * as tightly as the platform allows: only a device owner may wipe, and the
     * credential is removed first so the reset cannot be blocked by a lock
     * screen. The platform offers several wipe routes and they are not
     * interchangeable across builds, so they are tried in turn rather than
     * committing to one flag combination.
     *
     * wipeData is asynchronous on some builds, so success means "the platform
     * accepted the request", not "the device is already reset". Reporting
     * otherwise would be a claim the app cannot verify.
     */
    private fun wipeDevice(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        payload: JSONObject,
    ) {
        checkOwner(dpm, admin)
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            error("wiping a device requires device-owner status, not just profile owner")
        }

        // A factory reset is refused while a credential is set, so the credential
        // is cleared first -- but only when there actually is one. Wipe must not
        // depend on the passcode flow succeeding: on a device with no lock screen
        // the clear is unnecessary, and on a locked device Android may require
        // the user to confirm the current credential once before Fleet can remove
        // it. Aborting the wipe in either case would make wipe unusable, so a
        // failure here is logged and the reset is still requested: the platform
        // refuses a reset that cannot proceed, and that refusal is reported back
        // rather than guessed at here.
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguard.isDeviceSecure || keyguard.isKeyguardSecure) {
            runCatching { clearPasscode(context, dpm, admin) }
                .onFailure { e ->
                    Log.w(TAG, "wipe: passcode could not be cleared, requesting reset anyway", e)
                }
        }

        // Flag combinations are not a reliable basis for this call. Two values
        // are already known to be refused on this device build -- 9
        // (SILENTLY|EXTERNAL_STORAGE) and 3 (EXTERNAL_STORAGE|RESET_PROTECTION)
        // -- both rejected with the same generic "User 0 is a system user and
        // cannot be removed", which is a refusal from the wipe path itself
        // rather than flag validation, since two different values producing an
        // identical message rules validation out.
        //
        // So rather than guess a fourth number, the remaining routes are tried
        // in order of how faithfully each honours the request, and every
        // failure is recorded. If they all fail, the command now reports what
        // was actually attempted instead of a bare platform string, which is
        // the only useful input for diagnosing an OEM-specific wipe path.
        val failures = mutableListOf<String>()
        val attempts = mutableListOf<Pair<String, () -> Unit>>()
        if (payload.optBoolean("wipe_external_storage", true)) {
            attempts += "wipeData(WIPE_EXTERNAL_STORAGE)" to {
                dpm.wipeData(DevicePolicyManager.WIPE_EXTERNAL_STORAGE)
            }
        }
        attempts += "wipeData(0)" to { dpm.wipeData(0) }
        // wipeDevice() takes a flags int too, but it drives the dedicated
        // device-owner "wipe and reboot" path rather than the flag-validated
        // wipeData path, so it can succeed where every wipeData(flags) form is
        // refused. It is last because the device reboots as part of the call.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            attempts += "wipeDevice(0)" to {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) dpm.wipeDevice(0)
            }
        }

        for ((label, attempt) in attempts) {
            try {
                attempt()
                Log.w(TAG, "wipeDevice: $label accepted; the device will erase itself")
                return
            } catch (e: Exception) {
                Log.w(TAG, "wipeDevice: $label was refused", e)
                failures += "$label: ${e.message}"
            }
        }
        error(
            "the device refused every wipe route Fleet tried -- " +
                failures.joinToString("; "),
        )
    }

    private fun clearPasscode(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
    ) {
        checkOwner(dpm, admin)

        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

        // Nothing to clear: the goal state is already met. Reported as success
        // rather than attempted, because running the reset on an already-open
        // device can itself fail on some builds and would then report a
        // failure for a request that was already satisfied.
        if (!keyguard.isDeviceSecure && !keyguard.isKeyguardSecure) {
            Log.w(TAG, "clearPasscode: device reports no lock screen; nothing to clear")
            PasswordToken.clearSetByFleet(context)
            return
        }

        // An empty credential still has to satisfy the device owner's own
        // requirements on some builds, so a policy that forbids one is relaxed
        // for the duration of the reset and put back immediately afterwards --
        // including on the failure path, so a refused clear cannot leave the
        // device permanently unlocked by policy.
        val original = PasswordPolicy.relaxForEmpty(dpm, admin)
        try {
            applyPasscodeChange(context, dpm, admin, "")
        } finally {
            PasswordPolicy.restore(dpm, admin, original)
        }

        // If something in the policy refused to be lowered, say so here rather
        // than only in a log. The reset above is attempted either way -- Android
        // may well accept an empty credential regardless, and refusing to try
        // because of a policy change we could not make would be worse than
        // asking. But when it does refuse, this is the reason, and it is the
        // only place that still knows which requirement was involved.
        val stuck = PasswordPolicy.unrelaxable(dpm, admin, original)
        if (stuck.isNotEmpty()) {
            Log.w(TAG, "clearPasscode: the device would not lower ${stuck.joinToString()}")
        }

        // Both routes report success through a return value, so confirm the
        // credential is actually gone instead of taking their word for it.
        if (keyguard.isDeviceSecure || keyguard.isKeyguardSecure) {
            error("the device still reports a secure lock screen after the reset")
        }
        PasswordToken.clearSetByFleet(context)
        Log.w(TAG, "clearPasscode: the screen lock was removed")
    }

    /**
     * Sets a lock-screen passcode where there is none.
     *
     * Refuses when a credential is already set, rather than overwriting it,
     * because silently replacing a PIN an administrator did not mean to touch is
     * the more damaging of the two mistakes. The dashboard offers both commands
     * and shows which one applies, and "change" is the one to reach for when a
     * screen lock is already in place.
     */
    private fun setPasscode(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        payload: JSONObject,
    ) {
        checkOwner(dpm, admin)
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguard.isDeviceSecure || keyguard.isKeyguardSecure) {
            error(
                "this device already has a screen lock, so this would replace it. " +
                    "Use change passcode instead.",
            )
        }
        applyPasscodeChange(context, dpm, admin, payload = payload)
        PasswordToken.markSetByFleet(context)
        Log.w(TAG, "setPasscode: a screen lock is now set")
    }

    /**
     * Replaces the device's lock-screen passcode.
     *
     * Refuses when there is no credential, for the mirror-image reason: with no
     * passcode on the device there is nothing to change, and reporting that as
     * "changed" would leave an administrator believing a device is protected
     * when it is not.
     */
    private fun changePasscode(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        payload: JSONObject,
    ) {
        checkOwner(dpm, admin)
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguard.isDeviceSecure && !keyguard.isKeyguardSecure) {
            error(
                "this device has no screen lock set, so there is nothing to change. " +
                    "Use set passcode instead.",
            )
        }
        applyPasscodeChange(context, dpm, admin, payload = payload)
        PasswordToken.markSetByFleet(context)
        Log.w(TAG, "changePasscode: the screen lock passcode was replaced")
    }

    /** Retain this internal compatibility seam for existing outcome tests. */
    internal fun dismissalFailure(outcome: NotificationDismissOutcome): String? =
        DismissNotificationCommandHandler.dismissalFailure(outcome)

    /**
     * Lets someone standing at a locked device in: the credential is removed,
     * and the lock screen is then asked to come down.
     *
     * Distinct from clear_passcode, which stops once the credential is gone. An
     * administrator unlocking a device with a person in front of it wants that
     * person to walk straight in, not to meet a lock screen they can now swipe
     * past. The credential is removed by the same code path, so this inherits
     * its properties -- the reset token is spent rather than bypassed, the
     * password policy is relaxed for the duration and restored afterwards, and
     * the outcome is verified rather than assumed.
     *
     * The dismissal outcome is reported as success either way. Having removed
     * the credential, the device is open to anyone who can swipe it; a lock
     * screen the platform declined to take down is its decision, not a failure
     * of this command, and failing it here would leave an administrator
     * believing the device is still passcode-protected when it is not.
     */
    private fun unlockDevice(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
    ) {
        clearPasscode(context, dpm, admin)
        val outcome = KeyguardDismissActivity.dismiss(context)
        Log.w(TAG, "unlockDevice: credential removed; $outcome")
    }

    /**
     * The shared body of the set, change and clear commands: check the token is
     * usable, validate the requested passcode against the device owner's policy,
     * then hand it to Android.
     *
     * The passcode is never logged, and neither is any part of the command that
     * carries it. It travels in the command payload over the authenticated
     * channel and is consumed on the device; the only trace left behind here is
     * a success or a reason for failure.
     */
    private fun applyPasscodeChange(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        newPassword: String? = null,
        payload: JSONObject? = null,
    ) {
        val passcode = newPassword ?: run {
            val requested = payload?.optString("passcode").orEmpty()
            if (requested.isEmpty()) error("the command carried no passcode")
            requested
        }

        // Find out what the device can currently do. Most of the ways passcode
        // control can be unavailable stop the command here, because no route
        // would be attempted: an Android version without tokens, or a keystore
        // that refused to hold one.
        //
        // A token that is merely *pending* -- stored, but not yet active because
        // the user has not confirmed their existing credential -- does not stop
        // it. The direct reset below is a separate API that the platform gates
        // differently, and it is accepted on builds that never activate a token
        // at all. Failing here instead would throw that route away without ever
        // asking, and would report the token's explanation as if it were the
        // only possible answer.
        val state = PasswordToken.ensureProvisioned(context, dpm, admin)
        if (!state.supported || state.storageError != null) {
            error(state.blockedReason ?: "passcode control is not available on this device")
        }

        // An admin may set the device's requirements and satisfy them in one
        // step. Applied before validation, so a passcode chosen to meet the
        // policy the admin just asked for is accepted rather than refused
        // against the previous one. A request that names no policy at all
        // changes nothing, which is the common case: an admin just wants the
        // device's existing requirements honoured.
        val requested = payload?.optJSONObject("policy")
        if (requested != null && requested.names()?.length() != 0) {
            PasswordPolicy.apply(
                dpm,
                admin,
                quality = requested.intOrNull("quality"),
                minLength = requested.intOrNull("min_length"),
                // The required-complexity setter exists on Android 12+. Passing it to an older
                // device would be a silent no-op at best, so it is dropped here
                // rather than sent and ignored.
                complexity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    requested.intOrNull("complexity")
                } else {
                    null
                },
                minimums = PasswordPolicy.Minimums(
                    digits = requested.intOrNull("min_digits"),
                    letters = requested.intOrNull("min_letters"),
                    symbols = requested.intOrNull("min_symbols"),
                    nonLetter = requested.intOrNull("min_non_letter"),
                    upperCase = requested.intOrNull("min_uppercase"),
                    lowerCase = requested.intOrNull("min_lowercase"),
                ),
            )
        }

        // Whether the device's own requirements accept this passcode.
        //
        // An empty credential is exempt, and deliberately so. Removing a lock
        // screen is the one case where "no passcode" is the intended outcome
        // rather than a mistake, and whether Android will actually drop the
        // credential is the platform's judgement, not a second opinion worth
        // having here. A device whose policy demands a digit, a letter and a
        // symbol would otherwise refuse every clear and every unlock with an
        // error that named a requirement nobody had asked to keep -- and it
        // would do so before Android was ever asked, so the clear could never
        // succeed no matter how often it was retried. The policy is still
        // relaxed around the reset below, so the platform is not blocked by it
        // either; this simply stops Fleet from pre-empting the decision.
        //
        // Set and change are unaffected: both reject an empty passcode before
        // getting here, so this only ever applies to clear and unlock.
        if (passcode.isNotEmpty()) {
            val problems = PasswordPolicy.violations(PasswordPolicy.read(dpm, admin), passcode)
            if (problems.isNotEmpty()) {
                error(
                    "this device's password policy will not accept that passcode: " +
                        problems.joinToString("; "),
                )
            }
        }

        // The reset-password token is the only route, and the deprecated direct
        // reset that used to be a second one no longer exists.
        //
        // AOSP removed resetPassword() for device administrators and it now
        // throws "Device admin can no longer call resetPassword()" on every
        // call. It is still attempted below, because a build old enough to
        // accept it is the only case where it can work, but a refusal of that
        // specific kind is reported as "this platform has no such route" rather
        // than as a route that was tried and failed. Listing it alongside a real
        // failure made every error read as though a working alternative had been
        // exhausted, which is the opposite of what is true on a modern device.
        val attempts = mutableListOf<String>()

        val viaToken = runCatching {
            PasswordToken.apply(context, dpm, admin, passcode)
        }.onFailure { e ->
            attempts += "reset-password token: ${e.message}"
            Log.w(TAG, "passcode change: the reset-password route was refused", e)
        }.getOrDefault(false)

        if (!viaToken) {
            var directAvailable = true
            val direct = runCatching {
                @Suppress("DEPRECATION")
                dpm.resetPassword(passcode, 0)
            }.onFailure { e ->
                directAvailable = !e.isDirectResetRemoved()
                if (directAvailable) {
                    attempts += "direct reset: ${e.message}"
                }
                Log.w(TAG, "passcode change: the direct route was refused", e)
            }.getOrDefault(false)
            if (direct) {
                Log.w(TAG, "passcode change: applied via the direct reset")
            } else {
                error(
                    if (directAvailable) {
                        "the device refused the passcode change on both routes -- " +
                            attempts.joinToString("; ")
                    } else {
                        // No route exists to try, so name the one that is missing
                        // and the single step that enables it.
                        attempts.joinToString("; ").ifEmpty { "the reset-password token was not usable" }
                    },
                )
            }
        }
    }

    /**
     * Whether a failure is AOSP's removal of the direct reset rather than a
     * refusal worth retrying.
     *
     * `DevicePolicyManager.resetPassword` was deprecated and then withdrawn for
     * device administrators, and now throws this on every call regardless of the
     * policy in force. Distinguishing it matters because a real refusal and an
     * API that no longer exists need different things said about them: one is
     * worth another attempt, the other is a permanent property of the platform
     * and must not be presented as a route that Fleet has not yet exhausted.
     */
    internal fun Throwable.isDirectResetRemoved(): Boolean = directResetWithdrawn(this)

    private fun installApp(
        context: Context,
        cmd: JSONObject,
        onProgress: (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
        commandUuid: String = "",
    ) = synchronized(appOperationLock) {
        val catalogPackageName = cmd.optString("package_name")
        require(catalogPackageName.matches(Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+"))) { "Invalid APK package name" }
        val apkUrl = cmd.optString("apk_url")
        if (apkUrl.isBlank()) error("missing apk_url")
        val expectedSha256 = cmd.optString("sha256")
        if (!expectedSha256.matches(Regex("[a-fA-F0-9]{64}"))) throw AppOperationFailure("Install requires a valid APK SHA-256 checksum")

        AppInstaller.requireInstallationAllowed(context)

        val deviceId = DpcConfig.deviceIdentifier(context)
        val secret = DpcConfig.secret(context)
        if (deviceId == null || secret == null) error("device not enrolled")

        // The package this catalog entry previously resolved to: the install
        // the DPC most recently tracked, or the catalog package name itself.
        // If the update's APK has a different application ID, Android treats it
        // as a separate app and would keep BOTH packages installed; the
        // replaced package is removed after the new one is installed below.
        val previousPackage = DpcConfig.installedPackage(context, catalogPackageName)
            ?: catalogPackageName

        val identity = enrollmentIdentity(context)
        fun matchesInstalled(packageName: String) = runCatching {
            val source = context.packageManager.getApplicationInfo(packageName, 0).sourceDir
            AppInstaller.sha256(File(source)).equals(expectedSha256, true)
        }.getOrDefault(false)
        fun recordInstalled(packageName: String) {
            if (enrollmentIdentity(context) != identity) throw AppOperationFailure("Enrollment changed; app operation cancelled")
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            try {
                if (!AppInstaller.policyKeepsHidden(context, packageName)) {
                    dpm.setApplicationHidden(adminComponent(context), packageName, false)
                }
            } catch (error: Exception) {
                Log.w(TAG, "could not un-hide app after install (${error.javaClass.simpleName})")
            }
            DpcConfig.clearRemoved(context, packageName)
            DpcConfig.storeInstalledPackage(context, catalogPackageName, packageName)
            removeLegacyPackageVersion(context, previousPackage, packageName)
        }
        // Crash/reply-loss recovery: exact installed APK bytes avoid another
        // large download, or replacing the DPC again just to acknowledge it.
        if (matchesInstalled(previousPackage)) {
            recordInstalled(previousPackage)
            if (commandUuid.isNotBlank()) {
                val cached = File(context.noBackupFilesDir, "job-${AppOperationQueue.hash(commandUuid)}.apk")
                cached.delete()
                File(cached.path + ".part").delete()
            }
            return@synchronized
        }
        val apkFile = if (commandUuid.isNotBlank()) File(context.noBackupFilesDir, "job-${AppOperationQueue.hash(commandUuid)}.apk")
            else File.createTempFile("store-", ".apk", context.noBackupFilesDir)
        try {
            val reusable = apkFile.isFile && apkFile.length() > 0 && AppInstaller.sha256(apkFile).equals(expectedSha256, true)
            if (!reusable) {
                if (apkFile.exists()) check(apkFile.delete()) { "Could not clear obsolete APK staging file" }
                DpcApi.download(apkUrl, deviceId, secret, apkFile, onProgress, expectedSha256,
                    keepGoing = { enrollmentIdentity(context) == identity })
            }
            val installedPackageName = AppInstaller.archivePackageName(context, apkFile)
                ?: throw AppOperationFailure("APK package name could not be read; upload an Android-installable base APK")
            if (enrollmentIdentity(context) != identity) throw AppOperationFailure("Enrollment changed; APK installation cancelled")
            // The journal survives self replacement; the new DPC verifies its
            // installed APK bytes on restart. Never acknowledge before commit.
            if (installedPackageName == context.packageName) HeartbeatScheduler.start(context)
            val status = if (matchesInstalled(installedPackageName)) PackageInstaller.STATUS_SUCCESS
                else AppInstaller.install(context, installedPackageName, apkFile)
            if (status != PackageInstaller.STATUS_SUCCESS) {
                throw AppOperationFailure("Install failed with status $status: ${describeStatus(status)}")
            }
            recordInstalled(installedPackageName)
        } finally {
            apkFile.delete() // Installed packages live in Android's package store, not this download cache.
        }
    }

    // Removes an installed package that is the previous version of a catalog
    // app, the same way uninstallApp removes apps: a real uninstall on
    // device-owner devices, a verified hide in the managed profile on BYOD
    // devices. Best-effort: failures are logged, never thrown, because the new
    // version is already installed and functional. Also prunes bookkeeping so
    // the replaced package no longer counts as managed or appears in the
    // reported inventory.
    fun removeLegacyPackageVersion(context: Context, legacyPackage: String, currentPackage: String) {
        if (legacyPackage.isBlank() || legacyPackage == currentPackage) return
        if (legacyPackage == context.packageName) return // never the DPC itself
        try {
            AppInstaller.requireUninstallationAllowed(context, legacyPackage)
        } catch (_: IllegalStateException) {
            Log.w(TAG, "policy prevents cleanup of replaced package; reverse uninstall policy first")
            return
        }
        if (!isInstalled(context, legacyPackage)) {
            // Nothing installed to remove, but stale bookkeeping may still
            // reference the old package; clear it so it stops counting.
            DpcConfig.removeInstalledPackageForPackage(context, legacyPackage)
            return
        }
        Log.i(
            TAG,
            "catalog app changed packages from $legacyPackage to $currentPackage; removing the replaced package",
        )
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = adminComponent(context)
        try {
            dpm.setUninstallBlocked(admin, legacyPackage, false)
        } catch (e: Exception) {
            Log.w(TAG, "could not clear uninstall-block on $legacyPackage", e)
        }
        try {
            if (!dpm.isDeviceOwnerApp(context.packageName)) {
                // Profile owner (BYOD): a silent real uninstall is not
                // possible — hiding the app in the managed profile is the
                // deterministic removal (same as uninstallApp). Verify it took
                // effect before declaring success.
                dpm.setApplicationHidden(admin, legacyPackage, true)
                if (!dpm.isApplicationHidden(admin, legacyPackage)) {
                    Log.w(TAG, "could not hide replaced package $legacyPackage; verify manually")
                    return
                }
                DpcConfig.markRemoved(context, legacyPackage)
            } else {
                val status = AppInstaller.uninstall(context, legacyPackage)
                if (status != PackageInstaller.STATUS_SUCCESS) {
                    Log.w(TAG, "uninstall of replaced package $legacyPackage failed: ${describeStatus(status)}")
                    return
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not remove replaced package $legacyPackage", e)
            return
        }
        DpcConfig.removeInstalledPackageForPackage(context, legacyPackage)
        installedStoreApps.remove(legacyPackage)
    }

    // installAvailableApp installs a store app on behalf of the user tapping
    // Install/Update in the catalog UI. onProgress reports the APK download
    // progress (bytes so far, total when known) so the card can show it.
    fun installAvailableApp(
        context: Context,
        app: JSONObject,
        onProgress: (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
    ) {
        installApp(context, app, onProgress)
    }

    private fun uninstallApp(context: Context, cmd: JSONObject) {
        val catalogPackageName = cmd.optString("package_name")
        if (catalogPackageName.isBlank()) error("missing package_name")

        val installedPackageName = DpcConfig.installedPackage(context, catalogPackageName)
        if (installedPackageName == null) {
            // No managed install is tracked for this catalog entry — nothing to
            // remove (the app was already removed or never installed).
            return
        }

        if (!isInstalled(context, installedPackageName)) {
            // Already gone from the device (uninstalled or hidden as removed);
            // only the bookkeeping is left.
            DpcConfig.removeInstalledPackage(context, catalogPackageName)
            DpcConfig.clearRemoved(context, installedPackageName)
            installedStoreApps.remove(installedPackageName)
            return
        }

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = adminComponent(context)
        checkOwner(dpm, admin)
        // Make sure no policy blocks removal of the package.
        AppInstaller.requireUninstallationAllowed(context, installedPackageName)
        dpm.setUninstallBlocked(admin, installedPackageName, false)

        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            // BYOD (profile-owner) device: Android always asks the user to
            // confirm a real uninstall, so a fully silent PackageInstaller
            // removal is not possible on this device. Hiding the app in the
            // managed profile is the deterministic, silent removal a profile
            // owner can perform — it makes the app disappear from the device's
            // launcher/apps list immediately and it becomes unusable. We verify
            // on the device that the app is hidden before reporting success, so
            // the removal is checked, not assumed. No user-accepted dialog is
            // ever shown.
            dpm.setApplicationHidden(admin, installedPackageName, true)
            if (!dpm.isApplicationHidden(admin, installedPackageName)) {
                error("removal from the managed profile was not verified on the device")
            }
            // Verified removed: stop counting it as installed and exclude it
            // from the reported inventory (Fleet's copy then converges on the
            // next heartbeat).
            DpcConfig.markRemoved(context, installedPackageName)
            DpcConfig.removeInstalledPackage(context, catalogPackageName)
            installedStoreApps.remove(installedPackageName)
            return
        }

        // Fully managed (device owner): the system uninstalls silently; wait
        // for the result and verify the package is really gone.
        val status = AppInstaller.uninstall(context, installedPackageName)
        if (status != PackageInstaller.STATUS_SUCCESS) {
            val detail = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                "waiting for the user to confirm the uninstall on the device"
            } else {
                describeStatus(status)
            }
            error("uninstall failed (status $status): $detail")
        }
        if (isInstalled(context, installedPackageName)) {
            error("uninstall reported success but the package is still installed")
        }
        DpcConfig.removeInstalledPackage(context, catalogPackageName)
        installedStoreApps.remove(installedPackageName)
    }

    // ---------------------------------------------------------------------
    // App management (Task 2)
    //
    // Each of these is a reversible change to an app that is already installed,
    // which is what separates them from uninstall_app (destructive). Every one
    // verifies the resulting state on the device instead of trusting the setter
    // to have worked, because these calls are silent no-ops in several
    // situations that otherwise report success: disabling a system app the
    // device refuses to disable, hiding a launcher the user has pinned, or
    // suspending on a build that does not support it.
    // ---------------------------------------------------------------------

    /**
     * Resolves and validates the package_name every app command carries.
     *
     * Deliberately checks presence, not isInstalled: an app the DPC has hidden
     * is still on the device and still needs to be targetable by unhide, enable
     * and unsuspend.
     */
    private fun requirePackage(context: Context, cmd: JSONObject): String {
        val packageName = cmd.optString("package_name")
        if (packageName.isBlank()) error("missing package_name")
        if (!isPresent(context, packageName)) {
            error("$packageName is not installed on this device")
        }
        return packageName
    }

    /**
     * Hides or unhides an app from the launcher.
     *
     * This is reversible and is NOT the same as uninstalling: the app stays
     * installed, keeps its data, and reappears on unhide. It is also the
     * mechanism Fleet already uses to remove an app on profile-owner devices,
     * so a hidden app must be kept consistent with that bookkeeping: hiding
     * marks the package removed so it drops out of the DPC's own app list, and
     * unhiding clears the mark.
     */
    /**
     * Hides or unhides an app.
     *
     * "Hidden" here means what an administrator expects it to mean: the app is
     * no longer findable by the person using the device, while it keeps
     * running so it still does its job. That is deliberately NOT the same as
     * uninstalling or disabling -- either of those stops the app working, which
     * is the opposite of the intent.
     *
     * setApplicationHidden alone is not enough. It only removes the app from the
     * launcher; the app still shows up under Settings -> Apps, in the app
     * switcher, and in system-wide search. So the launcher entry points are
     * disabled as well, via setComponentEnabledSetting. DONT_KILL_APP is what
     * keeps the process alive across that change, so a hidden DPC still
     * heartbeats and still accepts commands.
     */
    private fun setAppHidden(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        cmd: JSONObject,
    ) {
        checkOwner(dpm, admin)
        val packageName = requirePackage(context, cmd)
        val hide = cmd.optBoolean("hidden", true)

        dpm.setApplicationHidden(admin, packageName, hide)
        val changedEntries = setLauncherEntriesEnabled(context, packageName, !hide)

        val verified = dpm.isApplicationHidden(admin, packageName)
        android.util.Log.i(
            "FleetDpc",
            "setAppHidden: $packageName hide=$hide verified=$verified entriesToggled=$changedEntries " +
                "isDeviceOwner=${dpm.isDeviceOwnerApp(context.packageName)} " +
                "isProfileOwner=${dpm.isProfileOwnerApp(context.packageName)}",
        )
        if (verified != hide) {
            // The launcher state is what the user actually sees, so a restore
            // that put the entry points back is a success even when the package
            // manager still flags the app as hidden. Reporting a hard error here
            // would make Unhide appear to fail while the app is genuinely usable
            // again, which is worse than reporting the partial state honestly.
            Log.w(
                TAG,
                "setAppHidden: $packageName launcher state restored (entriesToggled=$changedEntries) " +
                    "but setApplicationHidden still reports hidden=$verified",
            )
            if (changedEntries == 0) {
                // changedEntries==0 means the launcher exposed no entry point at
                // all -- the app has no MAIN/LAUNCHER activity the launcher can
                // resolve, so there was nothing to disable. Combined with the
                // package manager refusing the hide, that is the platform
                // declining rather than the DPC failing, and the two have very
                // different causes for the admin. Naming which one happened is
                // the difference between a message that can be acted on and one
                // that just says "could not hide".
                val isSystemApp = isSystemPackage(context, packageName)
                if (!hide && isSystemApp) {
                    error(
                        "Android does not allow $packageName to be hidden. It is a " +
                            "preinstalled system app (for example an updater or " +
                            "launcher component), and the platform protects those " +
                            "from being hidden. Uninstalling it is the only way to " +
                            "remove it, which also removes its updates.",
                    )
                }
                if (!hide && !hasLauncherEntry(context, packageName)) {
                    error(
                        "$packageName exposes no launcher entry, so there is no icon " +
                            "to hide. It is already absent from the home screen and app " +
                            "drawer; it can still be found in Settings under Apps.",
                    )
                }
                error("could not ${if (hide) "hide" else "unhide"} $packageName on this device")
            }
        }

        if (hide) {
            DpcConfig.markRemoved(context, packageName)
        } else {
            DpcConfig.clearRemoved(context, packageName)
        }
        android.util.Log.i(
            "FleetDpc",
            "setAppHidden: $packageName markedRemoved=${DpcConfig.isRemoved(context, packageName)}",
        )
    }

    /**
     * Enables or disables every launcher entry point an app exposes.
     *
     * Only components that advertise themselves as launchable are touched --
     * the MAIN/LAUNCHER activity and any launcher or app-info alias. Services,
     * receivers and the DPC's own management activities are deliberately left
     * alone: disabling those would stop the app working, which is the opposite
     * of hiding it.
     *
     * DONT_KILL_APP keeps the running process alive across the change, so a
     * hidden app keeps doing its job (and a hidden DPC keeps heartbeating).
     *
     * Returns how many components were changed, for the device log.
     */
    /**
     * Whether the package is preinstalled with the system image.
     *
     * Android refuses to hide these through DevicePolicyManager, so recognising
     * one is what lets the dashboard say "this is a system app and cannot be
     * hidden" instead of a bare failure the admin cannot act on.
     */
    private fun isSystemPackage(context: Context, packageName: String): Boolean {
        val appInfo = runCatching {
            context.packageManager.getApplicationInfo(
                packageName,
                PackageManager.MATCH_DISABLED_COMPONENTS or
                    PackageManager.MATCH_UNINSTALLED_PACKAGES,
            )
        }.getOrNull() ?: return false
        return (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    }

    /** Whether the package publishes anything the launcher can actually start. */
    private fun hasLauncherEntry(context: Context, packageName: String): Boolean {
        val resolved = runCatching {
            context.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                PackageManager.MATCH_DISABLED_COMPONENTS,
            )
        }.getOrNull()
        if (resolved != null && resolved.any { it.activityInfo?.packageName == packageName }) {
            return true
        }
        // The system launcher can be missing, restricted or a third-party one
        // that does not expose its index, so a failed query is not proof the app
        // has no icon. Fall back to the app's own manifest.
        return launcherComponentsFromManifest(context, packageName).isNotEmpty()
    }

    /**
     * The app's own MAIN/LAUNCHER activities, read from its manifest.
     *
     * PackageInfo.activities is public, but ActivityInfo.intentFilters is not
     * exposed in the public SDK, so the declared categories cannot be read
     * directly. It does exist at runtime, and reading it reflectively is enough
     * to identify a launcher entry that a system query missed -- which is the
     * difference between hiding an app and reporting that it cannot be hidden.
     *
     * Reflection here is read-only and best-effort: every failure returns an
     * empty set and the caller carries on, so a build that blocks it behaves
     * exactly as before.
     */
    private fun launcherComponentsFromManifest(context: Context, packageName: String): Set<String> {
        val found = HashSet<String>()
        val info = runCatching {
            context.packageManager.getPackageInfo(
                packageName,
                PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS,
            )
        }.getOrNull() ?: return found
        val activities = info.activities ?: return found
        val filtersField = runCatching {
            android.content.pm.ActivityInfo::class.java.getField("intentFilters")
        }.getOrNull() ?: return found
        activities.forEach { activity ->
            val filters = runCatching {
                filtersField.get(activity) as? Array<*>
            }.getOrNull() ?: return@forEach
            val isLauncher = filters.filterNotNull().any { filter ->
                val actions = runCatching {
                    filter.javaClass.getField("actions").get(filter) as? Array<*>
                }.getOrNull()
                val categories = runCatching {
                    filter.javaClass.getField("categories").get(filter) as? Array<*>
                }.getOrNull()
                val hasMain = actions?.any { it == Intent.ACTION_MAIN } ?: false
                val hasLauncher = categories?.any { it == Intent.CATEGORY_LAUNCHER } ?: false
                hasMain && hasLauncher
            }
            if (isLauncher && activity.name != null) {
                found.add(activity.name)
            }
        }
        return found
    }

    private fun setLauncherEntriesEnabled(context: Context, packageName: String, enabled: Boolean): Int {
        val pm = context.packageManager
        val launchable = HashSet<String>()

        // Restoring comes first and from the recorded state. An entry this DPC
        // disabled is, by definition, one the launcher no longer resolves, so
        // re-querying alone can come back empty and leave the app permanently
        // hidden. The record is what makes unhide reliable.
        if (enabled) {
            DpcConfig.rememberedHiddenEntry(context, packageName)?.let { remembered ->
                remembered.split('\n')
                    .filter { it.isNotBlank() }
                    .forEach { launchable.add(it.trim()) }
            }
        }

        // Read the app's own manifest, which finds a launcher entry even when the
        // system launcher cannot resolve it.
        launchable.addAll(launcherComponentsFromManifest(context, packageName))

        // Plus whatever the launcher can resolve right now, which covers an entry
        // that was never recorded (hidden by an older build) and catches a
        // launcher entry an app publishes in a non-obvious way.
        runCatching {
            pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                PackageManager.MATCH_DISABLED_COMPONENTS,
            )
        }.getOrNull()?.forEach { info ->
            if (info.activityInfo?.packageName == packageName) {
                info.activityInfo?.name?.let { launchable.add(it) }
            }
        }
        if (launchable.isEmpty()) {
            Log.w(TAG, "no launcher entry to ${if (enabled) "restore" else "disable"} for $packageName")
            return 0
        }

        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        var changed = 0
        launchable.forEach { component ->
            val ok = runCatching {
                // Three-argument form: the component's package is implied by the
                // ComponentName, and DONT_KILL_APP keeps the running process
                // alive so a hidden app keeps doing its job.
                pm.setComponentEnabledSetting(
                    android.content.ComponentName(packageName, component),
                    state,
                    PackageManager.DONT_KILL_APP,
                )
                true
            }.getOrElse { e ->
                Log.w(TAG, "could not toggle launcher component $packageName/$component", e)
                false
            }
            if (ok) {
                changed++
                if (enabled) {
                    Log.i(TAG, "restored launcher entry $packageName/$component")
                } else {
                    // Remember it only once it is genuinely disabled, so the
                    // record can never name a component that is still enabled.
                    DpcConfig.rememberHiddenEntry(context, packageName, component)
                }
            }
        }
        if (enabled) DpcConfig.forgetHiddenEntries(context, packageName)
        return changed
    }

    /**
     * Grants, denies, or resets a runtime permission on a managed app.
     *
     * This only works for the permissions the DPC declares as protected in its
     * manifest; anything else throws SecurityException, which is surfaced as a
     * command error naming the permission so the admin can tell "not grantable"
     * apart from "grant failed".
     *
     * The three states are meaningfully different and all three are supported:
     * GRANTED forces the grant regardless of policy, DENIED is a hard denial
     * that the user cannot work around, and DEFAULT hands the decision back to
     * the user's runtime-permission UI.
     */
    /**
     * Sets the device-wide default response to future runtime permission
     * requests.
     *
     * This is the one permission control a third-party DPC can actually enforce.
     * setPermissionGrantState only works for permissions the DPC declares as
     * <protected-permissions>, and that manifest element is system-only -- aapt2
     * rejects it outright, so a DPC that is not platform-signed has no authority
     * over any individual permission. Policy is the reachable half: AUTO_GRANT
     * has the system auto-approve requests for declared dangerous permissions,
     * AUTO_DENY silently rejects them, PROMPT restores the normal dialog.
     *
     * Two limits worth stating plainly: it is device-wide, not per-app, and it
     * governs FUTURE requests only. It does not revoke a permission an app
     * already holds.
     */
    private fun setPermissionPolicy(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        cmd: JSONObject,
    ) {
        checkOwner(dpm, admin)
        val policy = when (cmd.optString("policy")) {
            "auto_grant", "grant" -> DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT
            "auto_deny", "deny" -> DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY
            "prompt", "default" -> DevicePolicyManager.PERMISSION_POLICY_PROMPT
            else -> error("permission policy must be one of auto_grant, auto_deny or prompt")
        }
        dpm.setPermissionPolicy(admin, policy)
        // The getter is not public, so the requested value is reported rather
        // than a read-back. setPermissionPolicy throws on rejection, so
        // reaching the next line means the platform accepted it.
        Log.i(TAG, "setPermissionPolicy: policy=$policy applied")
    }

    private fun setAppPermission(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        cmd: JSONObject,
    ) {
        checkOwner(dpm, admin)
        val packageName = requirePackage(context, cmd)
        val permission = cmd.optString("permission")
        if (permission.isBlank()) error("missing permission")
        val state = when (cmd.optString("state")) {
            "grant" -> DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            "deny", "revoke" -> DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
            "reset", "default" -> DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
            else -> error("permission state must be one of grant, deny or reset")
        }

        try {
            dpm.setPermissionGrantState(admin, packageName, permission, state)
        } catch (e: SecurityException) {
            error(
                "$permission is not a permission this DPC may grant or revoke " +
                    "(it must be declared as a protected-permission in the DPC manifest): " +
                    e.message,
            )
        }
        val actual = dpm.getPermissionGrantState(admin, packageName, permission)
        if (actual == state) return

        // A grant that the platform quietly declines is NOT a device failure and
        // must not be reported as one. getPermissionGrantState returns DEFAULT
        // when the permission is not under this DPC's control, and a grant the
        // platform ignores can also come back as DEFAULT. Both mean "the OS
        // declined", which is a policy limit -- the permission has to be declared
        // as a protected-permission in the DPC manifest before a DPC may change
        // it. Reporting that plainly tells the admin what to fix, whereas
        // "did not reach the requested state (device reports 0)" reads like the
        // device malfunctioned.
        if (actual == DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT) {
            error(
                "$permission is not under this DPC's control, so the platform " +
                    "declined the change. Granting a permission a DPC did not " +
                    "declare as a protected-permission in its manifest is not " +
                    "permitted by Android; the permission still shows its own " +
                    "current state.",
            )
        }
        error("permission $permission is still in state $actual, not $state")
    }

    // Whether the package actually exists on the device, regardless of whether
    // the DPC has hidden it. This is the check the app management commands need:
    // "unhide this app" and "enable this app" are meaningless if the app is gone
    // but very meaningful if it is merely hidden, and using the isInstalled
    // definition below would reject both as "not installed".
    private fun isPresent(context: Context, packageName: String): Boolean = try {
        // MATCH_DISABLED_COMPONENTS is required: unhide targets apps this DPC
        // has already hidden, and hiding disables the app's launcher activity.
        // A flags=0 lookup throws NameNotFoundException for a package with no
        // enabled components, so requirePackage would reject the very app the
        // admin is trying to unhide and the command could never be applied.
        context.packageManager.getPackageInfo(
            packageName,
            PackageManager.MATCH_DISABLED_COMPONENTS or
                PackageManager.MATCH_UNINSTALLED_PACKAGES,
        )
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    // A package is "installed" only if it exists AND is not hidden by the DPC.
    // Hiding is how Fleet removes an app on profile-owner devices, so a hidden
    // app counts as removed everywhere the DPC looks (here, the inventory, and
    // the DPC app UI).
    private fun isInstalled(context: Context, packageName: String): Boolean {
        if (!isPresent(context, packageName)) return false
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        return !dpm.isApplicationHidden(adminComponent(context), packageName)
    }

    private fun describeStatus(status: Int): String = when (status) {
        PackageInstaller.STATUS_PENDING_USER_ACTION -> "user action required"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "blocked"
        PackageInstaller.STATUS_FAILURE_ABORTED -> "aborted"
        PackageInstaller.STATUS_FAILURE_INVALID -> "invalid"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "conflict"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "storage error"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "incompatible"
        else -> "unknown ($status)"
    }

    private fun checkOwner(dpm: DevicePolicyManager, admin: android.content.ComponentName) {
        val ok = dpm.isDeviceOwnerApp(admin.packageName) || isProfileOwnerCall(dpm, admin)
        if (!ok) error("not an active device/profile owner")
        // Best-effort activation check, refreshed below.
        if (!dpm.isAdminActive(admin) && !dpm.isDeviceOwnerApp(admin.packageName)) error("admin not active")
    }

    private fun isProfileOwnerCall(dpm: DevicePolicyManager, admin: android.content.ComponentName): Boolean =
        dpm.isProfileOwnerApp(admin.packageName)

    // applyProfile applies the merged configuration policy (an
    // androidmanagement.Policy fragment) delivered by Fleet. It maps the
    // practical subset of policy fields that a device/profile owner can enforce
    // to DevicePolicyManager calls. Unsupported fields and denied setters fail
    // the command; successful setters are read back before claiming verified.
    @Synchronized internal fun applyScheduledProfile(context: Context, cmd: JSONObject): JSONObject =
        applyProfile(context, context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager, adminComponent(context), cmd, scheduled = true)

    @Synchronized private fun applyProfile(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        cmd: JSONObject,
        scheduled: Boolean = false,
    ): JSONObject {
        checkOwner(dpm, admin)
        val checksum = cmd.optString("checksum")
        val profile = cmd.opt("profile")
        val next = when {
            profile is JSONObject -> profile
            profile == null || profile === JSONObject.NULL -> null
            else -> error("apply_profile payload 'profile' must be an object or null")
        }
        require(checksum.matches(Regex("[a-f0-9]{64}"))) { "apply_profile requires a SHA-256 checksum" }
        com.fleet.dpc.feature.configuration.ProfileScheduleRuntime.authorize(context, checksum)
        if (!scheduled) {
        val fence = ProfileCommandFence.accept(cmd.optLong("generation", 0), checksum,
            JSONObject(DpcConfig.profileCommandFence(context)))
        DpcConfig.storeProfileCommandFence(context, fence.toString())
        }
        val userManager = context.getSystemService(Context.USER_SERVICE) as UserManager
        val applications = ManagedApplicationPolicies(AndroidApplicationPolicyPlatform(context, dpm, admin))
        val old = DpcConfig.appliedConfigProfile(context)?.let { PolicySchema.normalize(JSONObject(it)) }
        if (next == null && old == null && DpcConfig.appliedConfigChecksum(context) != null &&
            checksum != DpcConfig.appliedConfigChecksum(context)) {
            error("cannot verify removal of a policy installed by an older DPC without saved profile state")
        }
        val alreadyMatches = checksum == DpcConfig.appliedConfigChecksum(context) && try {
            PolicyVerification.verify(dpm, admin, next, userManager, applications,
                { (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).lockTaskModeState },
                kioskVerification = { com.fleet.dpc.feature.devicepolicy.AndroidKiosk.matches(context, it) })
            true
        } catch (_: Exception) { false }
        val result = ProfileApplicationResult(checksum)
        // Track only settings that reach their setter, after validating capability
        // and input. A throwing setter may have partially changed platform state.
        var managed = old ?: JSONObject()
        fun setting(key: String, value: Any, operation: String) {
            val single = JSONObject().put(key, value)
            result.setting(key, operation, value, apply = {
                PolicySchema.validate(single, Build.VERSION.SDK_INT)
                if ((key in BrowserAppPolicySchema.fields || key == "fleetDpcKiosk") && next != null) BrowserAppPolicySchema.validateCombined(next)
                if (key == "bluetoothDisabled" && !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) {
                    throw UnsupportedOperationException("bluetoothDisabled: this device has no Bluetooth feature")
                }
                require(!(next?.has("passwordRequirements") == true && next.has("passwordPolicies") &&
                    key in setOf("passwordRequirements", "passwordPolicies"))) {
                    "passwordRequirements and passwordPolicies cannot both control the same screen lock"
                }
                if (!alreadyMatches) {
                    single.optJSONArray("fleetDpcApplications")?.let { apps ->
                        for (i in 0 until apps.length()) {
                            val name = apps.getJSONObject(i).getString("packageName")
                            require(name != context.packageName) { "the DPC cannot hide itself" }
                            require(isPresent(context, name)) { "policy application package is not installed: $name" }
                        }
                    }
                    managed = PolicySchema.managedState(managed, single)
                    DpcConfig.storeManagedConfig(context, managed.toString())
                    applyPolicySettings(context, dpm, admin, single, next ?: JSONObject())
                }
            }, readBack = {
                if (key in BrowserAppPolicySchema.fields) applications.verify(key, single.getJSONObject(key),next ?: JSONObject())
                else if (key == "statusBarDisabled") PolicyVerification.statusBarDisabled(dpm)
                else {
                    PolicyVerification.verify(dpm, admin, single, userManager, applications,
                        { (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).lockTaskModeState },
                        kioskVerification = { com.fleet.dpc.feature.devicepolicy.AndroidKiosk.matches(context, it) })
                    if (key == "fleetDpcKiosk") com.fleet.dpc.feature.devicepolicy.AndroidKiosk.report(context)
                        .put("policy_matches", com.fleet.dpc.feature.devicepolicy.AndroidKiosk.matches(context, single.getJSONObject(key)))
                    else PolicyVerification.observed(dpm, admin, key, userManager)
                }
            })
        }
        if (old != null) {
            val defaults = PolicySchema.resetValues(old)
            for (key in PolicySchema.removedKeys(old, next)) setting(key, defaults.get(key), "remove")
            val removedApps = PolicySchema.removedApplications(old, next)
            if (removedApps.length() > 0) setting("fleetDpcApplications", removedApps, "remove")
        }
        next?.keys()?.forEach { key -> setting(key, next.get(key), "apply") }
        if (result.awaitingVerification) {
            // Retain removal tombstones for heartbeat read-back as well as retry
            // evidence. Other remaining settings must not hide a restored browser.
            val readBackState = PolicySchema.readBackState(old,next)
            DpcConfig.storeReadBackConfig(context,checksum,readBackState.toString())
        }
        result.requireVerified()
        // Keep cleared baselines after whole-policy removal so a lost result POST
        // can be retried with fresh read-back of the removals, not an empty ACK.
        DpcConfig.storeVerifiedConfig(context, checksum, next?.toString() ?: old?.let { PolicySchema.resetValues(it).toString() })
        return result.json()
    }

    private fun applyPolicySettings(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        profile: JSONObject,
        complete: JSONObject = profile,
    ) {
        val keys = profile.keys()
        while (keys.hasNext()) {
            when (val key = keys.next()) {
                in BrowserAppPolicySchema.fields -> ManagedApplicationPolicies(AndroidApplicationPolicyPlatform(context, dpm, admin))
                    .apply(key, profile.getJSONObject(key),complete)
                "maximumTimeToLock" -> DpcSafe { dpm.setMaximumTimeToLock(admin, PolicySchema.parseMaximumTimeToLock(profile.get(key))) }
                "cameraDisabled" -> DpcSafe { dpm.setCameraDisabled(admin, profile.optBoolean(key)) }
                "screenCaptureDisabled" -> DpcSafe { dpm.setScreenCaptureDisabled(admin, profile.optBoolean(key)) }
                "keyguardDisabledFeatures" -> DpcSafe { dpm.setKeyguardDisabledFeatures(admin, KeyguardFeatures.parse(profile.get(key))) }
                "statusBarDisabled" -> PolicyVerification.applyStatusBar { dpm.setStatusBarDisabled(admin, profile.getBoolean(key)) }
                "passwordRequirements" -> applyPasswordRequirements(dpm, admin, profile.optJSONObject(key))
                "passwordPolicies" -> applyPasswordPolicies(dpm, admin, profile.optJSONArray(key))
                "passwordExpirationTimeout" -> DpcSafe { dpm.setPasswordExpirationTimeout(admin, profile.optLong(key)) }
                "bluetoothContactSharingDisabled" -> DpcSafe { dpm.setBluetoothContactSharingDisabled(admin, profile.optBoolean(key)) }
                "bluetoothDisabled", "setWallpaperDisabled", "funDisabled", "fleetDpcDebuggingDisabled", "factoryResetDisabled", "networkResetDisabled", "fleetDpcAppsControlDisabled" -> {
                    ProfileRestrictions.apply(key, profile.getBoolean(key), Build.VERSION.SDK_INT,
                        dpm.isDeviceOwnerApp(admin.packageName),
                        addRestriction = { dpm.addUserRestriction(admin, it) },
                        clearRestriction = { dpm.clearUserRestriction(admin, it) })
                }
                // The legacy setters for these were removed from the SDK on
                // Android 10+; the supported way to enforce them is user
                // restrictions on the managed profile.
                "dataRoamingDisabled" -> DpcSafe {
                    setUserRestriction(dpm, admin, UserManager.DISALLOW_DATA_ROAMING, profile.optBoolean(key))
                }
                "smsDisabled" -> DpcSafe {
                    setUserRestriction(dpm, admin, UserManager.DISALLOW_SMS, profile.optBoolean(key))
                }
                "wifiConfigDisabled" -> DpcSafe {
                    setUserRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_WIFI, profile.optBoolean(key))
                }
                "bluetoothConfigDisabled" -> DpcSafe {
                    setUserRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_BLUETOOTH, profile.optBoolean(key))
                }
                UsbPolicy.FILE_TRANSFER, UsbPolicy.DATA_SIGNALING -> UsbPolicy.apply(key, profile.getBoolean(key),
                    AndroidUsbPolicyPlatform(dpm, admin, context.getSystemService(Context.USER_SERVICE) as UserManager))
                "autoTimeRequired" -> DpcSafe {
                    dpm.setAutoTimeRequired(admin, profile.optBoolean(key))
                }
                "fleetDpcApplications" -> {
                    val apps = profile.getJSONArray(key)
                    for (i in 0 until apps.length()) {
                        val app = apps.getJSONObject(i)
                        val name = app.getString("packageName")
                        require(name != context.packageName) { "the DPC cannot hide itself" }
                        dpm.setApplicationHidden(admin, name, app.getBoolean("hidden"))
                    }
                }
                "fleetDpcKiosk" -> {
                    val kiosk = profile.getJSONObject(key)
                    com.fleet.dpc.feature.devicepolicy.AndroidKiosk.profile(context, kiosk)
                }
                else -> error("unsupported Fleet DPC profile field: $key")
            }
        }
    }

    private fun applyPasswordRequirements(
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        req: JSONObject?,
    ) {
        if (req == null || req === JSONObject.NULL) return
        ProfilePasswordRequirements.apply(req, AndroidProfilePasswordPlatform(dpm, admin))
        // passwordMaximumLength is not enforceable by the Fleet DPC in this
        // SDK; it is intentionally left unmapped.
    }

    // applyPasswordPolicies maps the AndroidManagement API passwordPolicies
    // array. The DPC runs device-wide (it has no separate managed profile), so
    // only SCOPE_DEVICE entries are applied; SCOPE_PROFILE entries are skipped
    // with a log. COMPLEXITY_* qualities use setRequiredPasswordComplexity on
    // API 31+ and legacy setPasswordQuality below that API. Schema validation
    // owns supported fields/scopes; denied setters and read-back mismatches fail
    // the command.
    private fun applyPasswordPolicies(
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        policies: JSONArray?,
    ) {
        if (policies == null || policies.length() == 0) return
        for (i in 0 until policies.length()) {
            val p = policies.optJSONObject(i) ?: continue
            val scope = p.optString("passwordScope", "SCOPE_DEVICE")
            if (scope == "SCOPE_PROFILE") {
                Log.d(TAG, "passwordPolicies[$i]: SCOPE_PROFILE not supported by the Fleet DPC; skipped")
                continue
            }
            setPasswordComplexity(dpm, admin, p.optString("passwordQuality", "COMPLEXITY_NONE"))
            if (p.has("minimumPasswordLength")) {
                ProfilePasswordRequirements.apply(
                    JSONObject().put("passwordMinimumLength", p.getInt("minimumPasswordLength")),
                    AndroidProfilePasswordPlatform(dpm, admin))
            }
            if (p.has("maximumPasswordsForWipe")) {
                DpcSafe { dpm.setMaximumFailedPasswordsForWipe(admin, p.optInt("maximumPasswordsForWipe")) }
            }
            if (p.has("passwordExpirationTimeout")) {
                DpcSafe { dpm.setPasswordExpirationTimeout(admin, p.optLong("passwordExpirationTimeout")) }
            }
            if (p.has("passwordHistoryLength")) {
                DpcSafe { dpm.setPasswordHistoryLength(admin, p.optInt("passwordHistoryLength")) }
            }
        }
    }

    private fun setPasswordComplexity(
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        quality: String,
    ) {
        if (Build.VERSION.SDK_INT >= 31) {
            dpm.setRequiredPasswordComplexity(
                when (quality) {
                    "COMPLEXITY_HIGH" -> DevicePolicyManager.PASSWORD_COMPLEXITY_HIGH
                    "COMPLEXITY_MEDIUM" -> DevicePolicyManager.PASSWORD_COMPLEXITY_MEDIUM
                    "COMPLEXITY_LOW" -> DevicePolicyManager.PASSWORD_COMPLEXITY_LOW
                    else -> DevicePolicyManager.PASSWORD_COMPLEXITY_NONE
                },
            )
            return
        }
        DpcSafe { dpm.setPasswordQuality(admin, legacyPasswordQuality(quality)) }
    }

    // Legacy setPasswordQuality mapping for COMPLEXITY_* qualities, used when
    // setRequiredPasswordComplexity is unavailable (API < 31).
    private fun legacyPasswordQuality(value: String): Int = when (value) {
        "COMPLEXITY_HIGH" -> DevicePolicyManager.PASSWORD_QUALITY_ALPHANUMERIC
        "COMPLEXITY_MEDIUM" -> DevicePolicyManager.PASSWORD_QUALITY_NUMERIC_COMPLEX
        "COMPLEXITY_LOW" -> DevicePolicyManager.PASSWORD_QUALITY_SOMETHING
        else -> DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED
    }

    private fun setUserRestriction(
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        key: String,
        disabled: Boolean,
    ) {
        if (disabled) dpm.addUserRestriction(admin, key) else dpm.clearUserRestriction(admin, key)
    }

    // Preserve the existing policy setter seam, but never swallow DPM failures.
    private inline fun DpcSafe(block: () -> Unit) {
        block() // A failed DevicePolicyManager call is a failed policy, never an acknowledgement.
    }

    /**
     * Queues a reboot rather than performing it immediately.
     *
     * Rebooting inside the command handler kills this process before it can post
     * the command results, so the server never learns the command was handled
     * and re-delivers it on the next heartbeat. That produced an endless reboot
     * loop: the device rebooted, came back, was sent the same command, and
     * rebooted again. Deferring by a few seconds lets the results request
     * complete first, so the command is marked handled before the device goes
     * down. The same reasoning applies to wipe, which is already deferred.
     */
    private fun scheduleReboot(
        context: Context,
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
    ) {
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            error("reboot requires device-owner status, not just profile owner")
        }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, HeartbeatAlarmReceiver::class.java).setAction(ACTION_REBOOT)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            2,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarm.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + 5_000,
            pendingIntent,
        )
        Log.w(TAG, "reboot: scheduled in 5s so command results can be reported first")
    }

    fun scheduleWipe(context: Context) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, HeartbeatAlarmReceiver::class.java).setAction(ACTION_WIPE)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarm.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + 5_000,
            pendingIntent,
        )
    }

    const val ACTION_WIPE = "com.fleet.dpc.action.WIPE"
    const val ACTION_REBOOT = "com.fleet.dpc.action.REBOOT"
    const val KEY_STORED_APK_PATH = "stored_apk_path"
}

/**
 * Whether a failure means the direct reset API is gone from this platform
 * entirely, rather than that the platform refused the request.
 *
 * `DevicePolicyManager.resetPassword` was deprecated and then withdrawn for
 * device administrators; on current Android it throws on every call whatever the
 * policy in force. That is a different kind of fact from a refusal, and it is
 * reported differently: a refusal means a working route declined, while this
 * means there is no second route at all.
 *
 * The whole cause chain is searched because the refusal is often wrapped by the
 * time it arrives, and it is walked defensively with a `seen` set because a
 * self-referential or mutually-referential chain is constructible and the
 * caller is a command worker that must not be left spinning.
 */
internal fun directResetWithdrawn(error: Throwable): Boolean {
    val seen = mutableSetOf<Throwable>()
    var cause: Throwable? = error
    while (cause != null && seen.add(cause)) {
        val message = cause.message.orEmpty()
        if (message.contains("can no longer call resetPassword", ignoreCase = true) ||
            (message.contains("resetPassword", ignoreCase = true) &&
                message.contains("deprecated", ignoreCase = true))
        ) {
            return true
        }
        cause = cause.cause
    }
    return false
}
