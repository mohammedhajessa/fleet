package com.fleet.dpc.core.persistence

import android.content.Context
import android.content.SharedPreferences

/** Persists enrollment, reporting state, and policy journals for the DPC. */
object DpcConfig {
    const val KEY_SERVER_URL = "server_url"
    const val KEY_DEVICE_ID = "device_identifier"
    const val KEY_SECRET = "secret"
    private const val KEY_REQUEST_SIGNING_BINDING = "request_signing_binding"
    private const val KEY_SIGNED_HOST_UUID = "signed_host_uuid"
    private const val KEY_PENDING_KEY_ROTATION = "pending_key_rotation"
    private const val KEY_PENDING_TRUSTED_ENROLLMENT = "pending_trusted_enrollment"
    private const val KEY_PENDING_KEY_RECOVERY = "pending_key_recovery"
    private const val KEY_KEY_RECOVERY_IN_PROGRESS = "key_recovery_in_progress"
    const val KEY_GATEWAY_URL = "gateway_url"
    const val KEY_MANAGEMENT_MODE = "management_mode"
    const val KEY_ENROLLED = "enrolled"

    /**
     * Epoch milliseconds of the last heartbeat the server accepted.
     *
     * Survives un-enrollment on purpose: it records what the server last heard,
     * which is a fact about the past rather than a credential. A device that was
     * removed and is being set up again should not present its stale enrollment
     * as if it were live, and it needs a baseline to show progress from.
     */
    internal const val KEY_LAST_HEARTBEAT_SUCCESS = "last_heartbeat_success_epoch_ms"

    /** Human-readable reason the most recent reporting attempt failed. */
    internal const val KEY_LAST_HEARTBEAT_FAILURE = "last_heartbeat_failure"
    const val KEY_DEFAULT_INTERVAL = "heartbeat_interval_seconds"

    /**
     * The smallest server-chosen heartbeat interval this device will honour.
     *
     * Fleet asks for a faster tick while file work is waiting on the device
     * (its PendingWorkHeartbeatIntervalSeconds), so this floor has to be low
     * enough to accept that request; a floor above it would round the ask up and
     * the fast cadence would silently never happen. It stays a floor so that a
     * server demanding something unreasonable still gets a bounded answer.
     */
    const val MIN_SERVER_HEARTBEAT_INTERVAL_SECONDS = 5
    internal const val KEY_INSTALLED_PACKAGE_PREFIX = "installed_package_"
    // Packages the DPC removed from the managed profile (hidden). They are
    // excluded from the reported app inventory, so a removed app no longer
    // counts as installed for this device.
    internal const val KEY_REMOVED_PACKAGE_PREFIX = "removed_package_"
    // Checksum of the last configuration policy the DPC applied to the device
    // (see apply_profile command). Re-sending the same checksum still reads back
    // DevicePolicyManager state; do not accept a stored checksum as compliance.
    internal const val KEY_APPLIED_CONFIG_CHECKSUM = "applied_config_checksum"
    internal const val KEY_READ_BACK_CONFIG_CHECKSUM = "read_back_config_checksum"
    internal const val KEY_APPLIED_CONFIG_PROFILE = "applied_config_profile"
    // Launcher entry points this DPC disabled in order to hide an app, keyed by
    // package then component. They are remembered because an already-disabled
    // component does not reliably reappear in a launcher query, so unhide cannot
    // rediscover what it has to re-enable. Without this a hide would be a
    // one-way trip.
    internal const val KEY_HIDDEN_ENTRY_PREFIX = "hidden_entry_"
    // Set on the personal side once a work profile has been provisioned, so the
    // app can show a success state instead of the enrollment form. Live profile
    // detection is preferred; this is the fallback when it is unavailable.
    internal const val KEY_WORK_PROFILE_CREATED = "work_profile_created"

    /**
     * Replay protection for signed configuration updates (see ConfigUpdate).
     *
     * A signature proves who wrote a URI, not that it is the newest thing they
     * wrote. Two facts have to be remembered to make a captured URI safe to
     * ignore: the nonces already applied (so an exact replay is refused for as
     * long as the URI is unexpired) and the newest issuance time applied (so a
     * validly signed but older URI cannot walk this device back onto an address
     * that has since been decommissioned).
     */
    internal const val KEY_CONFIG_NONCE_PREFIX = "config_nonce_"
    private const val KEY_CONFIG_COMMAND_RECEIPT = "config_command_receipt"
    internal const val KEY_LAST_CONFIG_IAT = "last_config_iat"

    /**
     * How many applied nonces are remembered.
     *
     * Bounded so replay protection cannot grow without limit on a device that
     * has been re-pointed many times over a long life. A nonce is only relevant
     * while its URI is unexpired, and URIs are short-lived, so the oldest ones
     * falling out of this window cannot resurrect a still-valid replay.
     */
    internal const val MAX_CONFIG_NONCES = 32

    internal fun kioskJournal(context: Context): String = prefs(context).getString("kiosk_journal", "{}") ?: "{}"
    internal fun profileCommandFence(context: Context): String = prefs(context).getString("profile_command_fence", "{}") ?: "{}"
    internal fun storeProfileCommandFence(context: Context, value: String) {
        check(prefs(context).edit().putString("profile_command_fence", value).commit()) { "profile command fence commit failed" }
    }
    internal fun storeKioskJournal(context: Context, value: String) {
        check(prefs(context).edit().putString("kiosk_journal", value).commit()) { "kiosk journal commit failed" }
    }
    internal fun kioskEnteredPackage(context: Context): String? = prefs(context).getString("kiosk_entered_package", null)
    internal fun storeKioskEnteredPackage(context: Context, value: String?) {
        check(prefs(context).edit().putString("kiosk_entered_package", value).commit()) { "kiosk callback commit failed" }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("fleet_dpc", Context.MODE_PRIVATE)

    internal fun profileScheduleState(context: Context): String? = prefs(context).getString("profile_schedule_state", null)
    internal fun profileScheduleRejected(context: Context): Boolean = prefs(context).getBoolean("profile_schedule_rejected", false)
    internal fun storeProfileScheduleRejected(context: Context, rejected: Boolean) {
        check(prefs(context).edit().putBoolean("profile_schedule_rejected", rejected).commit()) { "could not persist schedule rejection" }
    }
    internal fun storeProfileScheduleState(context: Context, state: String) {
        check(prefs(context).edit().putString("profile_schedule_state", state).commit()) { "could not persist profile schedule" }
    }

    fun serverUrl(context: Context): String? = prefs(context).getString(KEY_SERVER_URL, null)

    fun deviceIdentifier(context: Context): String? = prefs(context).getString(KEY_DEVICE_ID, null)

    @Synchronized
    internal fun requestSigningBinding(context: Context): String? = prefs(context).run {
        if (contains(KEY_KEY_RECOVERY_IN_PROGRESS)) null else getString(KEY_REQUEST_SIGNING_BINDING, null)
    }

    @Synchronized
    fun secret(context: Context): String? = prefs(context).run {
        if (contains(KEY_REQUEST_SIGNING_BINDING) || contains(KEY_KEY_RECOVERY_IN_PROGRESS)) null else getString(KEY_SECRET, null)
    }

    /** Stable per-enrollment identity independent of legacy secrets or routine key rotations. */
    @Synchronized
    internal fun enrollmentIdentity(context: Context): String? = prefs(context).run {
        if (!getBoolean(KEY_ENROLLED, false)) return@run null
        val server = getString(KEY_SERVER_URL, null)?.trimEnd('/') ?: return@run null
        val id = getString(KEY_SIGNED_HOST_UUID, null) ?: getString(KEY_DEVICE_ID, null) ?: return@run null
        "$server|$id"
    }

    fun managementMode(context: Context): String? = prefs(context).getString(KEY_MANAGEMENT_MODE, null)

    @Synchronized
    fun isEnrolled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENROLLED, false)

    internal fun hasPendingTrustedEnrollment(context: Context): Boolean = prefs(context).contains(KEY_PENDING_TRUSTED_ENROLLMENT)

    @Synchronized
    internal fun keyRecoveryInProgress(context: Context): Boolean = prefs(context).contains(KEY_KEY_RECOVERY_IN_PROGRESS)

    internal fun keyRecoveryStore(context: Context): TrustedEnrollmentStore = keyRecoveryStore(prefs(context))

    internal fun keyRecoveryStore(prefs: SharedPreferences): TrustedEnrollmentStore = object : TrustedEnrollmentStore {
        private fun checkEnrollment(state: TrustedEnrollmentState) {
            check(prefs.getBoolean(KEY_ENROLLED, false) &&
                state.recoveryDeviceId != null && prefs.getString(KEY_DEVICE_ID, null) == state.recoveryDeviceId &&
                prefs.getString(KEY_SERVER_URL, null)?.trimEnd('/') == state.serverUrl &&
                prefs.getString(KEY_MANAGEMENT_MODE, null) == state.mode) { "Enrollment state changed" }
        }

        override fun read(): TrustedEnrollmentState? = synchronized(DpcConfig) {
            prefs.getString(KEY_PENDING_KEY_RECOVERY, null)?.let(TrustedEnrollmentState::decode)?.also(::checkEnrollment)
        }

        override fun save(expected: TrustedEnrollmentState?, state: TrustedEnrollmentState) {
            synchronized(DpcConfig) {
                check(read() == expected) { "Recovery state changed" }
                checkEnrollment(state)
                val editor = prefs.edit().putString(KEY_PENDING_KEY_RECOVERY, state.encode())
                if (state.hostUuid != null) editor.putBoolean(KEY_KEY_RECOVERY_IN_PROGRESS, true)
                if (!editor.commit()) {
                    val rollback = prefs.edit().putString(KEY_PENDING_KEY_RECOVERY, expected?.encode())
                    if (expected?.hostUuid == null) rollback.remove(KEY_KEY_RECOVERY_IN_PROGRESS)
                    rollback.apply()
                    error("Could not persist pending recovery")
                }
            }
        }

        override fun confirm(state: TrustedEnrollmentState) {
            synchronized(DpcConfig) {
                check(state.hostUuid != null && read() == state && prefs.contains(KEY_KEY_RECOVERY_IN_PROGRESS)) {
                    "Recovery state changed"
                }
                val previousBinding = prefs.getString(KEY_REQUEST_SIGNING_BINDING, null)
                val previousHost = prefs.getString(KEY_SIGNED_HOST_UUID, null)
                val previousRotation = prefs.getString(KEY_PENDING_KEY_ROTATION, null)
                check(previousHost == null || previousHost == state.hostUuid) { "Recovered host binding changed" }
                // A credential change must not rewrite enrollment, endpoints,
                // owner settings, installed apps or policy journals.
                if (!prefs.edit().putString(KEY_REQUEST_SIGNING_BINDING, state.binding)
                        .putString(KEY_SIGNED_HOST_UUID, state.hostUuid)
                        .remove(KEY_SECRET).remove(KEY_PENDING_KEY_RECOVERY).remove(KEY_PENDING_KEY_ROTATION)
                        .remove(KEY_KEY_RECOVERY_IN_PROGRESS).commit()) {
                    prefs.edit().putString(KEY_REQUEST_SIGNING_BINDING, previousBinding)
                        .putString(KEY_SIGNED_HOST_UUID, previousHost)
                        .putString(KEY_PENDING_KEY_ROTATION, previousRotation)
                        .putString(KEY_PENDING_KEY_RECOVERY, state.encode())
                        .putBoolean(KEY_KEY_RECOVERY_IN_PROGRESS, true).apply()
                    error("Could not commit recovered reporting key")
                }
            }
        }
    }

    internal fun trustedEnrollmentStore(context: Context): TrustedEnrollmentStore {
        val prefs = prefs(context)
        return object : TrustedEnrollmentStore {
            override fun read(): TrustedEnrollmentState? =
                prefs.getString(KEY_PENDING_TRUSTED_ENROLLMENT, null)?.let(TrustedEnrollmentState::decode)

            override fun save(expected: TrustedEnrollmentState?, state: TrustedEnrollmentState) {
                synchronized(DpcConfig) {
                    check(!prefs.getBoolean(KEY_ENROLLED, false) && read() == expected) { "Enrollment state changed" }
                    if (!prefs.edit().putString(KEY_PENDING_TRUSTED_ENROLLMENT, state.encode()).commit()) {
                        prefs.edit().putString(KEY_PENDING_TRUSTED_ENROLLMENT, expected?.encode()).apply()
                        error("Could not persist pending enrollment")
                    }
                }
            }

            override fun confirm(pending: TrustedEnrollmentState) {
                synchronized(DpcConfig) {
                    check(!prefs.getBoolean(KEY_ENROLLED, false) && read() == pending) { "Enrollment state changed" }
                    val hostUuid = checkNotNull(pending.hostUuid)
                    val saved = prefs.edit()
                        .putString(KEY_SERVER_URL, pending.serverUrl)
                        .putString(KEY_DEVICE_ID, hostUuid)
                        .putString(KEY_MANAGEMENT_MODE, pending.mode)
                        .putString(KEY_REQUEST_SIGNING_BINDING, pending.binding)
                        .putString(KEY_SIGNED_HOST_UUID, hostUuid)
                        .putBoolean(KEY_ENROLLED, true)
                        .remove(KEY_PENDING_TRUSTED_ENROLLMENT)
                        .remove(KEY_SECRET)
                        .remove(KEY_GATEWAY_URL)
                        .commit()
                    if (!saved) {
                        // Failed commits can still change the in-memory view.
                        // Restore the recovery tuple before reporting failure.
                        prefs.edit().putString(KEY_PENDING_TRUSTED_ENROLLMENT, pending.encode())
                            .putBoolean(KEY_ENROLLED, false)
                            .remove(KEY_REQUEST_SIGNING_BINDING)
                            .remove(KEY_SIGNED_HOST_UUID)
                            .remove(KEY_DEVICE_ID)
                            .remove(KEY_MANAGEMENT_MODE)
                            .apply()
                        error("Could not commit trusted enrollment")
                    }
                }
            }
        }
    }

    // Durable write-ahead undo state for the two application-policy extensions.
    internal fun applicationPolicyJournal(context: Context, field: String): String? =
        prefs(context).getString("application_policy_journal_$field", null)

    internal fun storeApplicationPolicyJournal(context: Context, field: String, json: String) {
        check(prefs(context).edit().putString("application_policy_journal_$field", json).commit()) {
            "could not persist application policy recovery state"
        }
    }

    fun managedInstallationsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("policy_managed_installations_enabled", true)

    internal fun setManagedInstallationsEnabled(context: Context, enabled: Boolean) {
        check(prefs(context).edit().putBoolean("policy_managed_installations_enabled", enabled).commit()) {
            "could not persist managed installer policy"
        }
    }

    /**
     * When Fleet last confirmed this device was really there, in epoch
     * milliseconds, or 0 if never.
     *
     * Written after the server accepts a heartbeat *and* after a successful
     * enrollment, because both are authenticated round trips that prove the same
     * thing: this device reached this server and this server answered.
     *
     * Enrollment has to count. Without it a freshly enrolled device has no value
     * here until its first heartbeat lands, so the app spends those seconds
     * insisting it has "never reported" -- immediately after it was enrolled
     * successfully, and while nothing is actually wrong.
     */
    fun lastHeartbeatSuccess(context: Context): Long =
        prefs(context).getLong(KEY_LAST_HEARTBEAT_SUCCESS, 0L)

    fun recordHeartbeatSuccess(context: Context, atEpochMs: Long = System.currentTimeMillis()) {
        prefs(context).edit()
            .putLong(KEY_LAST_HEARTBEAT_SUCCESS, atEpochMs)
            .remove(KEY_LAST_HEARTBEAT_FAILURE)
            .apply()
    }

    /**
     * Why the last attempt to report failed, in words meant for a person.
     *
     * This exists because the alternative was guessing. A managed tablet reports
     * nothing, the dashboard says so, and the app says "not reporting" -- with no
     * way to distinguish a dead alarm, a frozen process, an unreachable tunnel and
     * a rejected secret. Those are four unrelated bugs in four unrelated places,
     * and the only diagnostic without this was a device attached by cable.
     *
     * Deliberately a human summary rather than a stack trace: whoever reads this is
     * standing in front of the tablet, not reading a bug report.
     */
    fun recordHeartbeatFailure(context: Context, reason: String) {
        prefs(context).edit()
            .putString(KEY_LAST_HEARTBEAT_FAILURE, reason.take(MAX_FAILURE_REASON_CHARS))
            .apply()
    }

    /** The recorded failure summary, or null if the last attempt got through. */
    fun lastHeartbeatFailure(context: Context): String? =
        prefs(context).getString(KEY_LAST_HEARTBEAT_FAILURE, null)

    /** Long enough for a host and status, short enough not to overflow the screen. */
    const val MAX_FAILURE_REASON_CHARS = 120

    /**
     * How long the reporting loop waits between heartbeats.
     *
     * The server chooses this and the range here is deliberately wide. It used to
     * be clamped to 10..15, which silently discarded the server's instruction
     * entirely: a value of 900 came back from Fleet and was quietly turned into
     * 15. So an unreachable server was asked for a report every fifteen seconds,
     * for as long as it stayed unreachable, from a device that may be on a metered
     * mobile connection. The clamp existed to stop a bad value, and it achieved
     * that by making a good value unusable; bounding it symmetrically is enough.
     *
     * The floor is the smallest interval Fleet is allowed to ask for, named
     * [MIN_SERVER_HEARTBEAT_INTERVAL_SECONDS]. When a dashboard is waiting on
     * file work, Fleet asks for a fast tick and the device has to be willing to
     * take it -- a floor above it would round the request up and the fast
     * cadence would never actually happen. The floor remains a floor, so a
     * server asking for something absurd still gets a bounded answer.
     */
    fun heartbeatIntervalSeconds(context: Context): Int =
        prefs(context).getInt(KEY_DEFAULT_INTERVAL, 15)
            .coerceIn(MIN_SERVER_HEARTBEAT_INTERVAL_SECONDS, 900)

    @Synchronized
    fun storeCredentials(
        context: Context,
        serverUrl: String,
        managementMode: String,
        deviceIdentifier: String,
        secret: String,
    ) {
        check(!hasPendingTrustedEnrollment(context)) { "Trusted enrollment is pending" }
        prefs(context).edit()
            .putString(KEY_SERVER_URL, serverUrl.trimEnd('/'))
            .putString(KEY_MANAGEMENT_MODE, managementMode)
            .putString(KEY_DEVICE_ID, deviceIdentifier)
            .putString(KEY_SECRET, secret)
            .putBoolean(KEY_ENROLLED, true)
            .apply()
    }

    /** Persists a Keystore-bound RFC 9421 enrollment and removes any legacy secret. */
    @Synchronized
    internal fun storeSignedCredentials(
        context: Context,
        serverUrl: String,
        managementMode: String,
        deviceIdentifier: String,
        hostUuid: String,
        signingBinding: String,
    ) {
        check(!hasPendingTrustedEnrollment(context)) { "Trusted enrollment is pending" }
        val saved = prefs(context).edit()
            .putString(KEY_SERVER_URL, serverUrl.trimEnd('/'))
            .putString(KEY_MANAGEMENT_MODE, managementMode)
            .putString(KEY_DEVICE_ID, deviceIdentifier)
            .putString(KEY_SIGNED_HOST_UUID, hostUuid)
            .putString(KEY_REQUEST_SIGNING_BINDING, signingBinding)
            .putBoolean(KEY_ENROLLED, true)
            .remove(KEY_SECRET)
            .remove(KEY_GATEWAY_URL)
            .commit()
        check(saved) { "Could not persist signed enrollment credentials" }
    }

    fun storeHeartbeatInterval(context: Context, seconds: Int) {
        if (seconds > 0) {
            prefs(context).edit().putInt(KEY_DEFAULT_INTERVAL, seconds).apply()
        }
    }

    /**
     * The remote gateway's base URL, learned from Fleet on every heartbeat.
     *
     * Stored rather than derived, because the agent cannot work out the public
     * URL itself: the gateway is reachable only through the same tunnel Fleet is
     * reachable through, and that address changes with the deployment.
     */
    fun gatewayUrl(context: Context): String? = prefs(context).getString(KEY_GATEWAY_URL, null)

    fun storeGatewayUrl(context: Context, url: String) {
        // An empty value means "Fleet could not tell us this time", which is not
        // the same as "the gateway moved": overwriting a known-good URL with a
        // blank one would take a working file channel down for no reason.
        if (url.isNotBlank()) {
            prefs(context).edit().putString(KEY_GATEWAY_URL, url).apply()
        }
    }

    internal data class EndpointBinding(
        val server: String,
        val device: String,
        val mode: String,
        val signingBinding: String,
        val hostUuid: String?,
    )

    @Synchronized
    internal fun endpointBinding(prefs: SharedPreferences): EndpointBinding? {
        if (!prefs.getBoolean(KEY_ENROLLED, false) || prefs.contains(KEY_KEY_RECOVERY_IN_PROGRESS)) return null
        val server = prefs.getString(KEY_SERVER_URL, null) ?: return null
        val device = prefs.getString(KEY_DEVICE_ID, null) ?: return null
        val mode = prefs.getString(KEY_MANAGEMENT_MODE, null) ?: return null
        val binding = prefs.getString(KEY_REQUEST_SIGNING_BINDING, null) ?: return null
        return EndpointBinding(server, device, mode, binding, prefs.getString(KEY_SIGNED_HOST_UUID, null))
    }

    internal fun endpointBinding(context: Context): EndpointBinding? = endpointBinding(prefs(context))

    private fun pendingRotation(prefs: SharedPreferences): TrustedEnrollmentState? =
        prefs.getString(KEY_PENDING_KEY_ROTATION, null)?.let(TrustedEnrollmentState::decode)

    internal fun rotationNeedsResume(context: Context): Boolean = rotationNeedsResume(prefs(context))

    internal fun rotationNeedsResume(prefs: SharedPreferences): Boolean = pendingRotation(prefs)?.hostUuid != null

    internal fun keyRotationStore(context: Context, binding: EndpointBinding): TrustedEnrollmentStore =
        keyRotationStore(prefs(context), binding)

    internal fun keyRotationStore(prefs: SharedPreferences, binding: EndpointBinding): TrustedEnrollmentStore =
        object : TrustedEnrollmentStore {
            override fun read(): TrustedEnrollmentState? = synchronized(DpcConfig) {
                check(endpointBinding(prefs) == binding) { "Enrollment or reporting key changed" }
                pendingRotation(prefs)
            }

            override fun save(expected: TrustedEnrollmentState?, state: TrustedEnrollmentState) {
                synchronized(DpcConfig) {
                    check(read() == expected && state.recoveryDeviceId == binding.device && state.mode == binding.mode &&
                        state.serverUrl == binding.server.trimEnd('/')) { "Rotation state changed" }
                    if (!prefs.edit().putString(KEY_PENDING_KEY_ROTATION, state.encode()).commit()) {
                        prefs.edit().putString(KEY_PENDING_KEY_ROTATION, expected?.encode()).apply()
                        error("Could not save reporting key rotation")
                    }
                }
            }

            override fun confirm(state: TrustedEnrollmentState) {
                synchronized(DpcConfig) {
                    check(read() == state && state.hostUuid != null &&
                        (binding.hostUuid == null || binding.hostUuid == state.hostUuid)) { "Rotation binding changed" }
                    if (!prefs.edit().putString(KEY_REQUEST_SIGNING_BINDING, state.binding)
                            .putString(KEY_SIGNED_HOST_UUID, state.hostUuid).remove(KEY_PENDING_KEY_ROTATION).commit()) {
                        prefs.edit().putString(KEY_REQUEST_SIGNING_BINDING, binding.signingBinding)
                            .putString(KEY_SIGNED_HOST_UUID, binding.hostUuid)
                            .putString(KEY_PENDING_KEY_ROTATION, state.encode()).apply()
                        error("Could not commit rotated reporting key")
                    }
                }
            }
        }

    @Synchronized
    internal fun commitEndpointUpdate(
        prefs: SharedPreferences,
        binding: EndpointBinding,
        serverUrl: String?,
        gatewayUrl: String?,
        nonce: String,
        iat: Long,
        expiresAt: Long,
        commandReceipt: String? = null,
    ): Boolean {
        if (endpointBinding(prefs) != binding || pendingRotation(prefs)?.hostUuid != null ||
            expiresAt <= System.currentTimeMillis() / 1000L ||
            iat <= lastAppliedConfigIat(prefs) || nonce in appliedConfigNonces(prefs)
        ) return false
        val previous = prefs.all.filterKeys {
            it == KEY_SERVER_URL || it == KEY_GATEWAY_URL || it == KEY_LAST_CONFIG_IAT || it == KEY_CONFIG_COMMAND_RECEIPT ||
                it.startsWith(KEY_CONFIG_NONCE_PREFIX)
        }
        val editor = prefs.edit()
        if (serverUrl != null) editor.putString(KEY_SERVER_URL, serverUrl)
        if (gatewayUrl != null) editor.putString(KEY_GATEWAY_URL, gatewayUrl)
        if (commandReceipt != null) editor.putString(KEY_CONFIG_COMMAND_RECEIPT, commandReceipt)
        recordConfigApplied(prefs, editor, nonce, iat)
        if (editor.commit()) return true

        // A failed disk write can still change SharedPreferences' in-memory view.
        val rollback = prefs.edit().remove(KEY_GATEWAY_URL).remove(KEY_LAST_CONFIG_IAT)
            .remove(KEY_CONFIG_NONCE_PREFIX + nonce).remove(KEY_CONFIG_COMMAND_RECEIPT)
        for ((key, value) in previous) {
            when (value) {
                is String -> rollback.putString(key, value)
                is Long -> rollback.putLong(key, value)
                is Boolean -> rollback.putBoolean(key, value)
            }
        }
        rollback.apply()
        return false
    }

    internal fun configCommandAcknowledged(prefs: SharedPreferences, receipt: String): Boolean =
        prefs.getString(KEY_CONFIG_COMMAND_RECEIPT, null) == receipt

    /** Nonces already applied by a signed configuration update. */
    internal fun appliedConfigNonces(prefs: SharedPreferences): Set<String> =
        prefs.all.keys
            .filter { it.startsWith(KEY_CONFIG_NONCE_PREFIX) }
            .map { it.removePrefix(KEY_CONFIG_NONCE_PREFIX) }
            .toSet()

    /** Newest configuration issuance time already applied, or 0 if none. */
    internal fun lastAppliedConfigIat(prefs: SharedPreferences): Long =
        prefs.getLong(KEY_LAST_CONFIG_IAT, 0L)

    /**
     * Records an applied configuration so it cannot be replayed or rolled back.
     *
     * The nonce is stored under a prefix rather than in a set-valued key so that
     * a single [SharedPreferences] commit stays a flat, cheap write. When more
     * than [MAX_CONFIG_NONCES] have accumulated the oldest are dropped: a nonce
     * only matters while its URI is unexpired, and those are short-lived.
     */
    internal fun recordConfigApplied(prefs: SharedPreferences, nonce: String, iat: Long) {
        val editor = prefs.edit()
        recordConfigApplied(prefs, editor, nonce, iat)
        editor.apply()
    }

    private fun recordConfigApplied(prefs: SharedPreferences, editor: SharedPreferences.Editor, nonce: String, iat: Long) {
        editor.putBoolean(KEY_CONFIG_NONCE_PREFIX + nonce, true)
        if (iat > lastAppliedConfigIat(prefs)) editor.putLong(KEY_LAST_CONFIG_IAT, iat)

        val existing = prefs.all.keys.filter { it.startsWith(KEY_CONFIG_NONCE_PREFIX) }
        if (existing.size >= MAX_CONFIG_NONCES) {
            // Drop enough to make room, oldest first is not tracked precisely;
            // any bounded eviction is acceptable because expiry, not this window,
            // is what ultimately bounds a replay.
            existing.take(existing.size - MAX_CONFIG_NONCES + 1).forEach { editor.remove(it) }
        }
    }

    fun storeInstalledPackage(context: Context, catalogPackageName: String, installedPackageName: String) {
        prefs(context).edit()
            .putString(KEY_INSTALLED_PACKAGE_PREFIX + catalogPackageName, installedPackageName)
            .apply()
    }

    fun installedPackage(context: Context, catalogPackageName: String): String? =
        prefs(context).getString(KEY_INSTALLED_PACKAGE_PREFIX + catalogPackageName, null)

    fun installedPackages(context: Context): Map<String, String> =
        prefs(context).all.mapNotNull { (key, value) ->
            if (!key.startsWith(KEY_INSTALLED_PACKAGE_PREFIX) || value !is String) return@mapNotNull null
            key.removePrefix(KEY_INSTALLED_PACKAGE_PREFIX) to value
        }.toMap()

    fun removeInstalledPackage(context: Context, catalogPackageName: String) {
        prefs(context).edit().remove(KEY_INSTALLED_PACKAGE_PREFIX + catalogPackageName).apply()
    }

    // Removes every catalog→installed mapping that points at the given package.
    // Used when an updated APK changes application IDs, so stale bookkeeping
    // does not keep counting the replaced package as a managed app.
    fun removeInstalledPackageForPackage(context: Context, installedPackageName: String) {
        val editor = prefs(context).edit()
        for ((catalog, installed) in installedPackages(context)) {
            if (installed == installedPackageName) editor.remove(KEY_INSTALLED_PACKAGE_PREFIX + catalog)
        }
        editor.apply()
    }

    /**
     * The launcher entry points previously disabled in order to hide an app, as
     * a newline-separated list. Null when this app was never hidden, or when the
     * entries have already been restored.
     */
    fun rememberedHiddenEntry(context: Context, packageName: String): String? =
        prefs(context).getString(KEY_HIDDEN_ENTRY_PREFIX + packageName, null)
            ?.takeIf { it.isNotBlank() }

    /**
     * Records a launcher entry point that was disabled to hide an app, so unhide
     * can put it back even though a disabled component may no longer be
     * discoverable by querying the launcher. Entries accumulate, because an app
     * can legitimately publish more than one launcher entry.
     */
    fun rememberHiddenEntry(context: Context, packageName: String, component: String) {
        val key = KEY_HIDDEN_ENTRY_PREFIX + packageName
        val existing = prefs(context).getString(key, null)
        val merged = if (existing.isNullOrBlank()) {
            component
        } else {
            (existing.split('\n').map { it.trim() }.filter { it.isNotBlank() } + component)
                .distinct()
                .joinToString("\n")
        }
        prefs(context).edit().putString(key, merged).apply()
    }

    fun forgetHiddenEntries(context: Context, packageName: String) {
        prefs(context).edit().remove(KEY_HIDDEN_ENTRY_PREFIX + packageName).apply()
    }

    fun markRemoved(context: Context, packageName: String) {
        prefs(context).edit().putBoolean(KEY_REMOVED_PACKAGE_PREFIX + packageName, true).apply()
    }

    fun isRemoved(context: Context, packageName: String): Boolean =
        prefs(context).getBoolean(KEY_REMOVED_PACKAGE_PREFIX + packageName, false)

    fun clearRemoved(context: Context, packageName: String) {
        prefs(context).edit().remove(KEY_REMOVED_PACKAGE_PREFIX + packageName).apply()
    }

    fun appliedConfigChecksum(context: Context): String? =
        prefs(context).getString(KEY_APPLIED_CONFIG_CHECKSUM, null)

    fun appliedConfigProfile(context: Context): String? =
        prefs(context).getString(KEY_APPLIED_CONFIG_PROFILE, null)

    fun readBackConfigChecksum(context: Context): String? =
        prefs(context).getString(KEY_READ_BACK_CONFIG_CHECKSUM, null)

    fun storeReadBackConfig(context: Context, checksum: String, profile: String?) {
        check(prefs(context).edit().remove(KEY_APPLIED_CONFIG_CHECKSUM)
            .putString(KEY_READ_BACK_CONFIG_CHECKSUM,checksum).putString(KEY_APPLIED_CONFIG_PROFILE,profile).commit()) {
            "could not save read-back policy state"
        }
    }

    /** Persist the policy and its verified checksum together, or retry on the next delivery. */
    fun storeVerifiedConfig(context: Context, checksum: String, profile: String?) {
        check(prefs(context).edit().putString(KEY_APPLIED_CONFIG_CHECKSUM, checksum)
            .remove(KEY_READ_BACK_CONFIG_CHECKSUM)
            .putString(KEY_APPLIED_CONFIG_PROFILE, profile).commit()) { "could not save verified policy state" }
    }

    /** Save attempted keys before setters: partial failures must still be removable after a restart. */
    fun storeManagedConfig(context: Context, profile: String?) {
        check(prefs(context).edit().remove(KEY_APPLIED_CONFIG_CHECKSUM)
            .remove(KEY_READ_BACK_CONFIG_CHECKSUM)
            .putString(KEY_APPLIED_CONFIG_PROFILE, profile).commit()) { "could not save managed policy state" }
    }

    fun storeAppliedConfigChecksum(context: Context, checksum: String) {
        prefs(context).edit().putString(KEY_APPLIED_CONFIG_CHECKSUM, checksum).apply()
    }

    fun markWorkProfileCreated(context: Context) {
        prefs(context).edit().putBoolean(KEY_WORK_PROFILE_CREATED, true).apply()
    }

    fun clearWorkProfileCreated(context: Context) {
        prefs(context).edit().remove(KEY_WORK_PROFILE_CREATED).apply()
    }

    fun isWorkProfileCreated(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WORK_PROFILE_CREATED, false)

    /**
     * Wipes every stored preference, including the server URL.
     *
     * This is a full reset, not an un-enrollment. Un-enrolling must use
     * [clearEnrollment], which keeps the server URL so the enrollment form comes
     * back pre-filled.
     */
    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    /**
     * Drops the credentials that tie this device to one Fleet host, while keeping
     * the server URL so the enrollment form comes back pre-filled.
     *
     * The server URL is deliberately preserved. It is not a secret and not a
     * credential: it identifies *where* Fleet is, which does not change when a
     * host is deleted, and the administrator cannot be expected to retype it on a
     * tablet keyboard after every removal. It was the one thing lost by [clear]
     * that made the re-enrollment page unusable -- the form came back with both
     * fields blank and no indication of what belonged in them.
     *
     * Everything host-scoped goes, including anything a previous enrollment left
     * behind. Keeping hidden-launcher entries or an applied-policy checksum across
     * an un-enrollment would make the next enrollment apply a stale policy and
     * refuse to re-hide an app it believes it already hid.
     */
    fun clearEnrollment(context: Context) = clearEnrollment(prefs(context))

    /**
     * The un-enrollment itself, over the preference store rather than a Context.
     *
     * Taking the store directly is what makes this testable without an Android
     * runtime: the decision that matters is which keys survive a reset, and that
     * can be asserted against a plain map-backed implementation on the JVM.
     */
    @Synchronized
    internal fun clearEnrollment(prefs: SharedPreferences) {
        val serverUrl = prefs.getString(KEY_SERVER_URL, null)
        val lastSuccess = prefs.getLong(KEY_LAST_HEARTBEAT_SUCCESS, 0L)
        val editor = prefs.edit().clear()
        if (!serverUrl.isNullOrBlank()) {
            editor.putString(KEY_SERVER_URL, serverUrl)
        }
        // Kept deliberately: when the server last heard from this device is a
        // historical fact, not a credential. It is also what lets a device being
        // re-enrolled show that it has started reporting again.
        editor.putLong(KEY_LAST_HEARTBEAT_SUCCESS, lastSuccess)
        editor.apply()
    }
}
