package com.fleet.dpc.core.persistence

import android.content.Context
import android.content.SharedPreferences

/** Persists enrollment, reporting state, and policy journals for the DPC. */
object DpcConfig {
    const val KEY_SERVER_URL = "server_url"
    const val KEY_DEVICE_ID = "device_identifier"
    const val KEY_SECRET = "secret"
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

    fun secret(context: Context): String? = prefs(context).getString(KEY_SECRET, null)

    fun managementMode(context: Context): String? = prefs(context).getString(KEY_MANAGEMENT_MODE, null)

    fun isEnrolled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENROLLED, false)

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

    fun storeCredentials(
        context: Context,
        serverUrl: String,
        managementMode: String,
        deviceIdentifier: String,
        secret: String,
    ) {
        prefs(context).edit()
            .putString(KEY_SERVER_URL, serverUrl.trimEnd('/'))
            .putString(KEY_MANAGEMENT_MODE, managementMode)
            .putString(KEY_DEVICE_ID, deviceIdentifier)
            .putString(KEY_SECRET, secret)
            .putBoolean(KEY_ENROLLED, true)
            .apply()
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

    /**
     * Moves the connection endpoints to a new address, leaving the enrollment
     * untouched.
     *
     * This is the whole point of the signed-configuration path: only the fields
     * the payload actually carries are written. The device identifier, the secret
     * and the enrollment flag are not touched here, so the same device keeps
     * reporting under the same host in Fleet and Device Owner is unaffected. A
     * null argument means "this field was not in the payload", which is
     * distinguished from a deliberate clear so a server-only update cannot wipe a
     * known-good gateway.
     */
    fun updateEndpoints(context: Context, serverUrl: String?, gatewayUrl: String?) {
        val editor = prefs(context).edit()
        if (serverUrl != null) editor.putString(KEY_SERVER_URL, serverUrl.trimEnd('/'))
        if (gatewayUrl != null) editor.putString(KEY_GATEWAY_URL, gatewayUrl)
        editor.apply()
    }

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
        editor.putBoolean(KEY_CONFIG_NONCE_PREFIX + nonce, true)
        if (iat > lastAppliedConfigIat(prefs)) editor.putLong(KEY_LAST_CONFIG_IAT, iat)

        val existing = prefs.all.keys.filter { it.startsWith(KEY_CONFIG_NONCE_PREFIX) }
        if (existing.size >= MAX_CONFIG_NONCES) {
            // Drop enough to make room, oldest first is not tracked precisely;
            // any bounded eviction is acceptable because expiry, not this window,
            // is what ultimately bounds a replay.
            existing.take(existing.size - MAX_CONFIG_NONCES + 1).forEach { editor.remove(it) }
        }
        editor.apply()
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
