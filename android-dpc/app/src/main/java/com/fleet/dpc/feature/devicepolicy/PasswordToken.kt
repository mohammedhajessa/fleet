package com.fleet.dpc.feature.devicepolicy

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Fleet's remote control over a device's screen lock.
 *
 * Android gives a device owner no way to change or remove a lock-screen
 * credential directly. The supported route is a *reset password token*: a
 * 32-byte secret the admin hands to the platform, which the platform then
 * spends on `resetPasswordWithToken` to set, replace or remove the credential
 * on the admin's behalf.
 *
 * Two properties of that token drive the whole design here:
 *
 *  - The platform holds the token, not the app. There is no public getter for
 *    it, so the app cannot ask "is my token still the one Android has?". It
 *    keeps its own copy, and only re-provisions when it can prove the platform
 *    cannot have it (see [ensureProvisioned]).
 *  - The token only becomes *active* once nobody is relying on a credential to
 *    get in. On a device with no screen lock it is active immediately. On a
 *    device that already has a PIN, pattern or password, Android makes the user
 *    confirm that credential once before it activates, and no admin can skip
 *    that. That is deliberate: it is what stops a stolen device whose DPC has
 *    been tampered with from having its PIN rotated out from under the owner.
 *    The app therefore reports the distinction rather than hiding it -- a
 *    command that cannot yet run says which of the two situations it is in.
 *
 * The token is credential-grade material, so it is sealed with a key that lives
 * in the Android keystore and never leaves it, and only the ciphertext is
 * written to disk. If the keystore cannot be used the token is not stored at
 * all -- there is no plaintext fallback, because a downgrade to "works but
 * unprotected" is exactly the sort of silent weakening this avoids.
 */
object PasswordToken {

    private const val TAG = "PasswordToken"

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "fleet_dpc_reset_password_token"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private const val PREFS = "fleet_dpc_secure"
    private const val KEY_CIPHERTEXT = "reset_password_token_ciphertext"
    private const val KEY_IV = "reset_password_token_iv"
    private const val KEY_PROVISIONED = "reset_password_token_provisioned"
    // When Fleet itself set the credential that is currently on the device.
    // Recorded because it is the difference between "the user chose this PIN
    // and Fleet has never touched it" and "this is the PIN an administrator
    // set", which changes what an admin should expect a rotation to do.
    private const val KEY_SET_BY_FLEET = "passcode_set_by_fleet"
    // A re-arm of the stored token was already attempted in this credential
    // state, and whether it was refused. Retrying it every heartbeat would hand
    // Android a new token over and over, and Android treats each one as a
    // replacement, so the attempt is made once and its answer remembered.
    private const val KEY_REARM_ATTEMPTED = "reset_token_rearm_attempted"
    private const val KEY_REARM_ERROR = "reset_token_rearm_error"
    // When the platform was last handed a token, in epoch millis.
    //
    // Reported to the server because it is the only way to tell a confirmation
    // that counts from one that does not. Android activates a pending token when
    // the user enters their credential *after* the token was set, so a user who
    // unlocked the device before Fleet last issued a token has not done the thing
    // that activates it -- and re-enrolling issues a new token, which restarts
    // the requirement. Without a timestamp, "I unlocked it and it did not work" is
    // indistinguishable from "I unlocked it at the wrong time".
    private const val KEY_TOKEN_SET_AT = "reset_token_set_at"

    private fun recordRearmAttempt(context: Context, error: String?) {
        prefs(context).edit()
            .putBoolean(KEY_REARM_ATTEMPTED, true)
            .putString(KEY_REARM_ERROR, error)
            .apply()
    }

    private fun lastRearmError(context: Context): String? =
        prefs(context).getString(KEY_REARM_ERROR, null)

    private fun recordTokenSetAt(context: Context) {
        prefs(context).edit().putLong(KEY_TOKEN_SET_AT, System.currentTimeMillis()).apply()
    }

    private fun tokenSetAt(context: Context): Long? =
        prefs(context).getLong(KEY_TOKEN_SET_AT, 0L).takeIf { it > 0L }

    /**
     * What Fleet can currently do with the lock screen, as of one check. Reported
     * to the server on every heartbeat so the dashboard can show passcode control
     * as ready or blocked instead of letting an admin find out by pressing a
     * button and reading a failure.
     */
    data class State(
        /** A token is stored locally and was handed to the platform. */
        val tokenStored: Boolean,
        /** The platform will honour the token right now. */
        val tokenActive: Boolean,
        /** The device currently has a credential set. */
        val deviceSecure: Boolean,
        /** The token flow exists on this Android version at all (API 26+). */
        val supported: Boolean,
        /** Fleet set the credential that is on the device now. */
        val setByFleet: Boolean,
        /** Set when the token was (re)created during this check. */
        val provisionedNow: Boolean = false,
        /** Why secure storage is unavailable, if it is. */
        val storageError: String? = null,
        /**
         * What the platform said when it was last asked to take a reset token,
         * or null if it took it or was never asked.
         *
         * This is the difference between "the token is not active" and "the
         * token cannot be set at all", which look identical from the outside and
         * need opposite responses. A refusal here is reported rather than logged,
         * because the only way to tell the two apart is the platform's own words
         * and nothing else on the device holds them.
         */
        val tokenError: String? = null,
        /**
         * When the platform was last handed a token, in epoch millis, or null if
         * never. The user must enter their credential *after* this to activate a
         * pending token, so this is what turns "I unlocked it" into something
         * that can be checked against.
         */
        val tokenSetAt: Long? = null,
    ) {
        /**
         * Whether a passcode command can run without the user doing anything
         * first. An unlocked-but-tokenless device is the one case where a
         * stored token is genuinely wrong, because an active token is what the
         * platform reports when no credential is set.
         */
        val canControlImmediately: Boolean
            get() = supported && tokenStored && tokenActive

        /**
         * Whether a passcode command is worth sending at all.
         *
         * This is weaker than [blockedReason] == null on purpose. A token that is
         * pending confirmation leaves the *other* route -- the deprecated direct
         * reset, which the platform gates differently -- still untried, and on
         * many builds that one is accepted without the user doing anything. Only
         * an Android version without tokens, or a keystore that refused to hold
         * one, means there is genuinely no route left to attempt.
         */
        val commandPossible: Boolean
            get() = supported && storageError == null

        /**
         * The one-line reason passcode control is unavailable, or null when it
         * is available. Written for an administrator reading the dashboard, so
         * it names the action needed rather than the API that refused.
         */
        val blockedReason: String?
            get() = when {
                !supported ->
                    "this Android version has no reset-password token support"
                storageError != null ->
                    "the reset token could not be stored securely: $storageError"
                !tokenStored ->
                    "the device has no reset-password token yet; re-enroll it"
                // A refusal is reported ahead of the "unlock once" advice on
                // purpose. Both leave the token inactive, but the advice is only
                // true when the platform holds a token and is waiting on the
                // user to confirm it. When the platform refused the token there
                // is nothing to confirm, and telling an administrator to unlock
                // the device sends them to repeat something that cannot help.
                //
                // The escrow form of that refusal is permanent, so it gets a
                // second sentence saying so. The escrow data a reset token lives
                // in is written once, when the user is created, and
                // `disableEscrowTokenOnNonManagedDevicesIfNeeded` destroys it if
                // the device is provisioned and unmanaged at that moment.
                // Recreating it would mean reinitialising the synthetic password,
                // which the framework refuses ("Cannot reinitialize SP") -- that
                // happens once per user, at creation. So on a user whose escrow
                // data is gone, no Fleet command can ever reach the screen lock.
                // The previous advice here -- "set a passcode in the device's own
                // settings once and this will work" -- sent administrators to a
                // screen that cannot help, because escrow data is not a
                // consequence of having a passcode.
                tokenError != null ->
                    "the device would not accept Fleet's reset token: $tokenError" +
                        if (tokenError.contains("escrow", ignoreCase = true)) {
                            ". Android creates that escrow data once, when the user" +
                                " is created, and destroys it permanently if the device" +
                                " was not managed at the time. It cannot be recreated" +
                                " without resetting the device, and the direct reset" +
                                " API was withdrawn as well, so no Fleet command can" +
                                " change this user's screen lock. It can only be" +
                                " changed or removed on the device itself"
                        } else {
                            ""
                        }
                deviceSecure && !tokenActive ->
                    "the user must unlock the device and enter their current " +
                        "passcode once, then this will work. On this Android " +
                        "version that is the only route: the direct reset API " +
                        "was withdrawn for device administrators"
                !tokenActive ->
                    "the device rejected Fleet's reset token"
                else -> null
            }
    }

    // ---------------------------------------------------------------- keystore

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * The AES key that seals the token, created on first use. Held by the
     * keystore rather than by the app, so the sealed token on disk is useless
     * to anything that can read the file but not the keystore.
     */
    private fun sealKey(): SecretKey? = runCatching {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) {
            existing
        } else {
            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                KEYSTORE_PROVIDER,
            )
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generator.generateKey()
        }
    }.onFailure { Log.w(TAG, "could not obtain the token sealing key", it) }.getOrNull()

    /**
     * Seals [token] and writes only the ciphertext and IV to disk. Returns false
     * when the keystore refuses, in which case nothing is written -- callers
     * must treat that as "no secure token" rather than retrying in the clear.
     */
    private fun writeToken(context: Context, token: ByteArray): Boolean {
        val key = sealKey() ?: return false
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val sealed = cipher.doFinal(token)
            prefs(context).edit()
                .putString(KEY_CIPHERTEXT, Base64.encodeToString(sealed, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putBoolean(KEY_PROVISIONED, true)
                .apply()
            true
        }.onFailure {
            Log.w(TAG, "could not seal the reset token; it is not stored", it)
        }.getOrDefault(false)
    }

    /**
     * Whether the platform needs to be handed the token again.
     *
     * True when the platform does not report our token as active and there is
     * independent evidence that it cannot hold it: either nothing is protecting
     * the device -- an active token is what the platform reports when no
     * credential is set, so "inactive" there means the token is gone -- or the
     * app has never recorded handing a token over, which means one it holds was
     * never accepted.
     *
     * The second case is the one that was missing. Without it, a device whose
     * set was refused reported "waiting for the user to confirm their passcode"
     * forever, because a credential was present and the only test was that
     * credential.
     *
     * Pure so the decision can be tested without a device: every branch below
     * is the difference between a passcode command that runs and one that is
     * refused for the life of the install.
     */
    internal fun shouldReArm(active: Boolean, deviceSecure: Boolean, tokenSetAt: Long?): Boolean =
        !active && (!deviceSecure || tokenSetAt == null)

    /** The stored token, or null when there is none or it cannot be unsealed. */
    fun storedToken(context: Context): ByteArray? {
        if (!prefs(context).getBoolean(KEY_PROVISIONED, false)) return null
        val ciphertext = prefs(context).getString(KEY_CIPHERTEXT, null) ?: return null
        val iv = prefs(context).getString(KEY_IV, null) ?: return null
        val key = sealKey() ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)),
            )
            cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP))
        }.onFailure { Log.w(TAG, "could not unseal the stored reset token", it) }.getOrNull()
    }

    // ------------------------------------------------------------- provisioning

    private fun isDeviceSecure(context: Context): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return keyguard.isDeviceSecure || keyguard.isKeyguardSecure
    }

    private fun tokenSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    /**
     * Makes sure the platform holds the same token this app has stored, and
     * reports what passcode commands are currently able to do.
     *
     * The token is created once and then left alone. That is deliberate on two
     * counts. Handing Android a *new* token is what disarms the current one, so
     * re-provisioning on every check would keep resetting the one confirmation a
     * user has already given and the token would never activate. And storing a
     * fresh token on every enrollment would mean the platform and the app could
     * disagree for no reason, since the app cannot read back what the platform
     * holds.
     *
     * The one case where the stored token is provably stale is an unlocked
     * device whose token is not active. Android reports a token as active
     * whenever no credential is set, so that combination means the platform
     * does not have it -- the app data outlived the device owner's copy, which
     * happens when the app is reinstalled. The stored bytes are re-provisioned
     * in that case only, so a genuine pending-confirmation token is preserved.
     */
    fun ensureProvisioned(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
    ): State {
        val supported = tokenSupported()
        val deviceSecure = isDeviceSecure(context)

        if (!supported) {
            return State(
                tokenStored = false,
                tokenActive = false,
                deviceSecure = deviceSecure,
                supported = false,
                setByFleet = false,
            )
        }

        val active = runCatching { dpm.isResetPasswordTokenActive(admin) }
            .onFailure { Log.w(TAG, "could not read the reset token state", it) }
            .getOrDefault(false)

        var stored = storedToken(context)
        if (stored == null) {
            // First time: create the token and hand it to the platform.
            stored = ByteArray(32).also { SecureRandom().nextBytes(it) }
            if (!writeToken(context, stored)) {
                return State(
                    tokenStored = false,
                    tokenActive = active,
                    deviceSecure = deviceSecure,
                    supported = true,
                    setByFleet = false,
                    storageError = "the Android keystore refused the token",
                )
            }
            val refusal = handToPlatform(context, dpm, admin, stored)
            // setResetPasswordToken's return value answers "did the platform take
            // the token", which is not the same question as "will the platform
            // honour it". On a device that already has a user-set credential the
            // answer to the first is yes and to the second is no, and reporting
            // the first as the second would tell Fleet a device is ready for
            // passcode commands when every one of them is about to be refused.
            val nowActive = refusal == null && platformTokenActive(dpm, admin)
            Log.w(TAG, "created a reset password token; refused=$refusal active=$nowActive")
            return State(
                tokenStored = true,
                tokenActive = nowActive,
                deviceSecure = deviceSecure,
                supported = true,
                setByFleet = prefs(context).getBoolean(KEY_SET_BY_FLEET, false),
                provisionedNow = true,
                tokenError = refusal,
            )
        }

        // Re-arm whenever the platform is provably not holding our token.
        //
        // !deviceSecure used to be the whole test, on the reasoning that a
        // platform reporting "no active token" on an unlocked device must have
        // lost the one it was given. That misses the other way the platform can
        // end up without it: it was never handed one. Every set is a
        // *replacement* that disarms whatever token is already in place, so a
        // set the platform refused -- or one made by a build that predates the
        // timestamp the app keeps -- leaves the app holding bytes the platform
        // has never seen. On a device that does have a credential the old test
        // reported that as "waiting for the user to confirm", and no confirmation
        // could ever come: there was nothing on the platform to confirm. Every
        // passcode command stayed refused, and the reason on the dashboard named
        // an unlock the user had already performed.
        //
        // tokenSetAt == null is the direct evidence that the platform was never
        // handed this token, so it re-arms on that too. The re-arm is still
        // attempted once per credential state rather than on every check,
        // because handing Android a token it did take and did leave pending is
        // what resets the one confirmation being waited on.
        if (shouldReArm(active, deviceSecure, tokenSetAt(context))) {
            if (prefs(context).getBoolean(KEY_REARM_ATTEMPTED, false)) {
                Log.w(TAG, "not re-arming again: the last attempt did not take")
                return State(
                    tokenStored = true,
                    tokenActive = false,
                    deviceSecure = deviceSecure,
                    supported = true,
                    setByFleet = prefs(context).getBoolean(KEY_SET_BY_FLEET, false),
                    tokenError = lastRearmError(context),
                )
            }

            val outcome = handToPlatform(context, dpm, admin, stored)
            recordRearmAttempt(context, outcome)
            Log.w(TAG, "re-armed the stored reset password token; refused=$outcome")

            // Read the real state back rather than trusting the call. A token
            // the platform took is not the same as one it will honour, and
            // reporting the first as the second claims a device is ready for
            // passcode commands when every one of them is about to be refused.
            val nowActive = outcome == null && platformTokenActive(dpm, admin)

            return State(
                tokenStored = true,
                tokenActive = nowActive,
                deviceSecure = deviceSecure,
                supported = true,
                setByFleet = prefs(context).getBoolean(KEY_SET_BY_FLEET, false),
                provisionedNow = true,
                tokenError = outcome,
                tokenSetAt = tokenSetAt(context),
            )
        }

        // Either the platform holds our token, or it has already been handed
        // one and is waiting on the user. Forget a failed re-arm so a later lock
        // or unlock can try again.
        prefs(context).edit().putBoolean(KEY_REARM_ATTEMPTED, false).apply()

        return State(
            tokenStored = true,
            tokenActive = active,
            deviceSecure = deviceSecure,
            supported = true,
            setByFleet = prefs(context).getBoolean(KEY_SET_BY_FLEET, false),
            tokenSetAt = tokenSetAt(context),
        )
    }

    /**
     * Hands [token] to the platform, recording the moment it was accepted.
     *
     * Returns the platform's reason for refusing, or null when it took the
     * token. The refusal is returned rather than only logged because "the token
     * is not active" and "the platform never took the token" look identical from
     * the outside and need opposite responses -- one is answered by the user
     * unlocking once, the other can never be, and only the platform's own words
     * separate them.
     */
    private fun handToPlatform(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        token: ByteArray,
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return "reset tokens require Android 8 or newer"
        val refusal = runCatching { dpm.setResetPasswordToken(admin, token) }
            .fold(
                onSuccess = { accepted ->
                    if (accepted) null else "the device declined the token without saying why"
                },
                onFailure = { e -> e.message ?: e.javaClass.simpleName },
            )
        if (refusal == null) recordTokenSetAt(context)
        return refusal
    }

    /**
     * Asks the platform whether it will honour the token it holds right now.
     *
     * The call is wrapped because some builds throw for a caller that is not a
     * device owner, and "could not ask" has to read as "not active" rather than
     * taking the heartbeat down.
     */
    private fun platformTokenActive(dpm: DevicePolicyManager, admin: ComponentName): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && runCatching { dpm.isResetPasswordTokenActive(admin) }
            .onFailure { Log.w(TAG, "could not read the reset token state", it) }
            .getOrDefault(false)

    /**
     * Spends the stored token on [password], where an empty string removes the
     * credential. Returns true when the platform accepted it.
     *
     * The caller is expected to have checked [State.canControlImmediately]; this
     * only reports what the platform said. A false return with no exception means
     * Android rejected the request, and the command layer turns that into a
     * reason the administrator can act on.
     */
    fun apply(context: Context, dpm: DevicePolicyManager, admin: ComponentName, password: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) error("reset tokens require Android 8 or newer")
        val token = storedToken(context)
        if (token == null) {
            error("Fleet has no reset-password token for this device; re-enroll it")
        }
        if (!dpm.isResetPasswordTokenActive(admin)) {
            error(
                "the reset token is not active. If the device already has a passcode, " +
                    "unlock it and enter the current passcode once, then retry -- Android " +
                    "requires the user to confirm before a token can clear a lock screen.",
            )
        }
        val accepted = dpm.resetPasswordWithToken(admin, password, token, 0)
        if (!accepted) error("the device rejected the passcode change")
        return true
    }

    /** Records that the credential now on the device was set by an administrator. */
    fun markSetByFleet(context: Context) {
        prefs(context).edit().putBoolean(KEY_SET_BY_FLEET, true).apply()
    }

    /** Forgets that Fleet set the credential, because there is no credential left. */
    fun clearSetByFleet(context: Context) {
        prefs(context).edit().putBoolean(KEY_SET_BY_FLEET, false).apply()
    }

    /**
     * Drops the token entirely. Called when the device is un-enrolling: the
     * platform copy stays (it cannot be disarmed without the credential going
     * with it, and leaving it costs nothing while the DPC is being removed), but
     * the local copy is credential-grade material that has no reason to outlive
     * the enrollment.
     */
    fun forget(context: Context) {
        prefs(context).edit().clear().apply()
        runCatching { KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }.deleteEntry(KEY_ALIAS) }
            .onFailure { Log.w(TAG, "could not delete the token sealing key", it) }
    }
}
