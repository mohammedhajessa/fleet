package com.fleet.dpc.feature.enrollment

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.app.admin.SystemUpdateInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.fleet.dpc.BuildConfig
import com.fleet.dpc.core.network.AndroidDeviceRequestKey
import com.fleet.dpc.core.network.DpcApi
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.core.network.isCertificateDateFailure
import com.fleet.dpc.core.network.serverTimeSkewMinutes
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.core.persistence.TrustedEnrollmentState
import com.fleet.dpc.feature.devicepolicy.FleetDeviceAdminReceiver
import com.fleet.dpc.feature.devicepolicy.OwnerUserRestrictions
import com.fleet.dpc.feature.devicepolicy.PasswordPolicy
import com.fleet.dpc.feature.devicepolicy.PasswordToken
import com.fleet.dpc.feature.devicepolicy.adminComponent
import com.fleet.dpc.feature.devicepolicy.isDeviceOwner
import com.fleet.dpc.feature.enrollment.EnrollmentCredential
import com.fleet.dpc.feature.heartbeat.HeartbeatScheduler
import com.fleet.dpc.feature.inventory.Capabilities
import com.fleet.dpc.feature.inventory.collectBatteryInfo
import com.fleet.dpc.feature.inventory.collectHardwareInfo
import com.fleet.dpc.feature.inventory.collectNetworkInfo
import com.fleet.dpc.feature.inventory.collectOsVersionFields
import com.fleet.dpc.feature.inventory.collectTelephonyInfo
import com.fleet.dpc.feature.inventory.openMemoryInventory
import com.fleet.dpc.feature.inventory.openStorageInventory
import com.fleet.dpc.feature.notifications.NotificationMonitor
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import javax.net.ssl.SSLException
import org.json.JSONArray
import org.json.JSONObject

/** Fleet's Capabilities.PasscodeTokenSetAt is *int64, not an epoch_ms object. */
internal fun passcodeTokenSetAtJsonValue(epochMillis: Long?): Any = epochMillis ?: JSONObject.NULL

/** Coordinates Fleet enrollment and supplies the inventory reported during enrollment and heartbeat. */
object EnrollmentWorker {
    private const val TAG = "FleetDpc"
    private val executor = Executors.newSingleThreadExecutor()

    fun enroll(
        context: Context,
        serverUrl: String,
        token: String,
        assignmentTo: String,
        managementMode: String,
        callback: (success: Boolean, detail: String) -> Unit,
    ) {
        executor.execute {
            if (DpcConfig.hasPendingTrustedEnrollment(context)) {
                callback(false, "Approved key enrollment is pending")
                return@execute
            }
            // Check clock skew before enrollment. A device clock outside a Fleet
            // TLS certificate's validity period can otherwise look like a generic
            // connection failure. This can happen if automatic time was never enabled.
            val clockSkewMinutes = serverTimeSkewMinutes(serverUrl)
            if (clockSkewMinutes != null && kotlin.math.abs(clockSkewMinutes) > 5) {
                val direction = if (clockSkewMinutes > 0) "behind" else "ahead of"
                Log.w(
                    TAG,
                    "device clock is ${kotlin.math.abs(clockSkewMinutes)} min $direction real time; " +
                        "TLS may fail until it is corrected",
                )
                callback(
                    false,
                    "This device's date and time are ${kotlin.math.abs(clockSkewMinutes)} " +
                        "minutes $direction of real time, which breaks the secure " +
                        "connection to Fleet. Set the date and time to automatic, " +
                        "then try again.",
                )
                return@execute
            }
            // Declared outside the try so the catch blocks below can name the
            // server that was actually contacted when reporting a failure.
            var enrolledServer: String? = null
            try {
                val (enrollServer, enrollToken) = resolveCredential(serverUrl, token, assignmentTo, managementMode)
                enrolledServer = enrollServer
                val deviceId = deviceIdentifier(context)
                val body = JSONObject().apply {
                    put("token", enrollToken)
                    put("device_identifier", deviceId)
                    put("assignment_to", assignmentTo)
                    put("hostname", Build.MODEL)
                    put("management_mode", managementMode)
                    put("dpc_version", BuildConfig.VERSION_NAME)
                    put("hardware_info", buildHardwareInfo(context))
                    put("os_info", buildOsInfo(context))
                    put("app_inventory", buildAppInventory(context))
                }
                if (enrollServer.startsWith("https://", ignoreCase = true)) {
                    val alias = "fleet_dpc_request_${java.util.UUID.randomUUID()}"
                    val signer = AndroidDeviceRequestKey.open(alias, null)
                    body.put("public_key", signer.publicKeySpki)
                    val resp = try {
                        DpcApi.postSignedEnroll(enrollServer, body, signer)
                    } catch (networkErr: java.io.IOException) {
                        // If the reply was lost after the server committed the Keystore binding,
                        // prove possession via /binding/verify to confirm enrollment cleanly.
                        runCatching {
                            DpcApi.post(
                                enrollServer,
                                com.fleet.dpc.core.network.HeartbeatHttp.VERIFY_BINDING,
                                JSONObject().put("enrollment_id", deviceId),
                                signer,
                            )
                        }.getOrElse { throw networkErr }
                    }
                    val hostUuid = resp.optString("host_uuid")
                    val keyId = resp.optString("key_id")
                    val server = resp.optString("server_url", enrollServer)
                    val mode = resp.optString("management_mode", managementMode)
                    if (hostUuid.isBlank() || keyId != signer.keyId) {
                        callback(false, "server did not confirm the device signing key")
                        return@execute
                    }
                    DpcConfig.storeSignedCredentials(context, server, mode, deviceId, hostUuid, "$alias:${signer.keyId}")
                    startEnrolledManagement(context)
                    callback(true, "enrolled $deviceId")
                    return@execute
                }
                val resp = DpcApi.post(enrollServer, "/api/v1/fleet/android_dpc/enroll", body)
                val secret = resp.optString("secret")
                val server = resp.optString("server_url", enrollServer)
                val mode = resp.optString("management_mode", managementMode)
                if (secret.isBlank()) {
                    callback(false, "server returned no secret")
                    return@execute
                }
                DpcConfig.storeCredentials(context, server, mode, deviceId, secret)
                startEnrolledManagement(context)
                callback(true, "enrolled $deviceId")
            } catch (e: HttpError) {
                Log.e(TAG, "enroll failed: server returned HTTP ${e.code}", e)
                // The status alone does not say which credential was refused.
                // 401/403 almost always mean the token was already spent or is
                // for a different Fleet instance, which is worth stating because
                // it is the single most common cause and it is not obvious from
                // "unauthorized".
                val hint = if (e.code == 401 || e.code == 403) {
                    " -- the token was rejected. It may already have been used, " +
                        "or it may belong to a different Fleet server."
                } else {
                    ""
                }
                callback(false, "server refused enrollment (HTTP ${e.code})$hint")
            } catch (e: SSLException) {
                // The server actually contacted, which may differ from what was
                // typed when /bootstrap reports the server's own idea of its URL.
                val target = enrolledServer ?: serverUrl
                Log.e(TAG, "enroll failed: TLS/SSL failure talking to $target", e)
                if (isCertificateDateFailure(e)) {
                    callback(
                        false,
                        "Fleet's certificate is not valid for this device's current date and time. " +
                            "Set the date and time to automatic, then try again. " +
                            "If the error persists, ask your administrator to check the server certificate.",
                    )
                    return@execute
                }
                callback(
                    false,
                    "could not establish a secure connection to $target. " +
                        "Check the server address, that its certificate is valid, and " +
                        "that this device's date and time are set automatically " +
                        "(${e.message ?: e.javaClass.simpleName}).",
                )
            } catch (e: UnknownHostException) {
                val target = enrolledServer ?: serverUrl
                Log.e(TAG, "enroll failed: unknown host $target", e)
                callback(false, "the server address '$target' could not be resolved")
            } catch (e: SocketTimeoutException) {
                val target = enrolledServer ?: serverUrl
                Log.e(TAG, "enroll failed: timed out talking to $target", e)
                callback(
                    false,
                    "timed out contacting $target. Check that the device can " +
                        "reach that address and port.",
                )
            } catch (e: Exception) {
                Log.e(TAG, "enroll failed", e)
                // The exception class is included because a bare message here is
                // frequently null or unrecognisable, which makes the failure
                // impossible to act on from the UI.
                val detail = e.message?.takeIf { it.isNotBlank() }
                callback(
                    false,
                    (detail ?: "unknown error") + " (" + e.javaClass.simpleName + ")",
                )
            }
        }
    }

    private fun startEnrolledManagement(context: Context) {
        OwnerUserRestrictions.enforce(context)
        // Start management as soon as the authenticated binding is persisted.
        HeartbeatScheduler.startReporting(context)
        DpcConfig.recordHeartbeatSuccess(context)
        runCatching {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (dpm.isDeviceOwnerApp(context.packageName)) {
                val state = PasswordToken.ensureProvisioned(context, dpm, adminComponent(context))
                Log.w(TAG, "enrollment: reset token stored=${state.tokenStored} active=${state.tokenActive} secure=${state.deviceSecure}")
            }
        }.onFailure { error ->
            Log.w(TAG, "reset-token provisioning failed; heartbeat is unaffected (${error.javaClass.simpleName})")
        }
    }

    internal fun prepareTrustedEnrollment(context: Context, server: String, callback: (Result<TrustedEnrollmentState>) -> Unit) {
        executor.execute {
            callback(runCatching {
                val store = DpcConfig.trustedEnrollmentStore(context)
                val url = server.ifBlank { store.read()?.serverUrl.orEmpty() }
                trustedEnrollment(context).prepare(url, trustedManagementMode(context))
            })
        }
    }

    internal fun completeTrustedEnrollment(context: Context, grant: String, callback: (Result<TrustedEnrollmentState>) -> Unit) {
        executor.execute {
            callback(runCatching {
                trustedEnrollment(context).complete(grant, trustedManagementMode(context)).also {
                    startEnrolledManagement(context)
                }
            })
        }
    }

    internal fun resumeTrustedEnrollment(context: Context, onConfirmed: () -> Unit) {
        executor.execute {
            val result = runCatching {
                if (DpcConfig.trustedEnrollmentStore(context).read()?.hostUuid == null ||
                    DpcConfig.isEnrolled(context)) null
                else trustedEnrollment(context).resume(trustedManagementMode(context))
            }.getOrNull()
            if (result != null) {
                startEnrolledManagement(context)
                onConfirmed()
            }
        }
    }

    private fun trustedEnrollment(context: Context) =
        TrustedEnrollment(DpcConfig.trustedEnrollmentStore(context), AndroidDeviceRequestKey::open, DpcApi.heartbeatHttp)

    internal fun prepareKeyRecovery(context: Context, callback: (Result<TrustedEnrollmentState>) -> Unit) {
        executor.execute {
            callback(runCatching {
                val mode = keyRecoveryMode(context)
                val server = checkNotNull(DpcConfig.serverUrl(context))
                val device = checkNotNull(DpcConfig.deviceIdentifier(context))
                keyRecovery(context).prepare(server, mode, device)
            })
        }
    }

    internal fun completeKeyRecovery(context: Context, grant: String, callback: (Result<TrustedEnrollmentState>) -> Unit) {
        executor.execute {
            callback(runCatching {
                keyRecovery(context).complete(grant, keyRecoveryMode(context)).also {
                    HeartbeatScheduler.startReporting(context)
                }
            })
        }
    }

    internal fun resumeKeyRecovery(context: Context, onConfirmed: () -> Unit) {
        executor.execute {
            val recovered = runCatching { keyRecovery(context).resume(keyRecoveryMode(context)) }.getOrNull()
            if (recovered != null) {
                HeartbeatScheduler.startReporting(context)
                onConfirmed()
            }
        }
    }

    private fun keyRecovery(context: Context) =
        TrustedEnrollment(DpcConfig.keyRecoveryStore(context), AndroidDeviceRequestKey::open, DpcApi.heartbeatHttp)

    private fun keyRecoveryMode(context: Context): String {
        check(DpcConfig.isEnrolled(context)) { "An existing enrollment is required" }
        return managedOwnerMode(context).also {
            check(it == DpcConfig.managementMode(context)) { "Enrollment management mode changed" }
        }
    }

    private fun trustedManagementMode(context: Context): String {
        check(!DpcConfig.isEnrolled(context)) { "This device is already enrolled" }
        return managedOwnerMode(context)
    }

    private fun managedOwnerMode(context: Context): String {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        return when {
            dpm.isDeviceOwnerApp(context.packageName) -> "device_owner"
            dpm.isProfileOwnerApp(context.packageName) -> "profile_owner"
            else -> error("Approved key enrollment requires a managed device or profile")
        }
    }

    /**
     * Turns whatever the user entered into the credential /enroll accepts,
     * returning the server to talk to and the token to present.
     *
     * The link Fleet's dashboard hands out carries the *Fleet enroll secret* —
     * the same one desktop hosts enroll with — while /enroll authenticates
     * against a DPC enrollment token instead. Presenting one to the other is
     * what produces the 401, so a Fleet enroll secret is exchanged for a real
     * token through /bootstrap, the endpoint the server provides for exactly
     * this. It mints a one-time token for the secret's team and also reports
     * the server's own idea of its URL, which is the one to talk to.
     *
     * A value /bootstrap rejects is not a Fleet enroll secret, so it is used as
     * a DPC token as-is. That keeps a token pasted straight from the API or the
     * database working, and is what makes the two entry paths indistinguishable
     * to the rest of the app.
     */
    private fun resolveCredential(
        serverUrl: String,
        secret: String,
        assignmentTo: String,
        managementMode: String,
    ): Pair<String, String> {
        val credential = EnrollmentCredential.normalize(secret)
        return try {
            val body = JSONObject().apply {
                put("enroll_secret", credential)
                put("assignment_to", assignmentTo)
                put("management_mode", managementMode)
            }
            val resp = DpcApi.post(serverUrl, "/api/v1/fleet/android_dpc/bootstrap", body)
            val token = resp.optString("enrollment_token")
            if (token.isBlank()) {
                serverUrl to credential
            } else {
                val server = resp.optString("server_url", serverUrl).trim().trimEnd('/')
                server to token
            }
        } catch (e: HttpError) {
            Log.i(TAG, "not a Fleet enroll secret (HTTP ${e.code}); using the value as a DPC token")
            serverUrl to credential
        } catch (e: Exception) {
            Log.w(TAG, "enroll secret exchange failed; using the value as a DPC token", e)
            serverUrl to credential
        }
    }

    fun deviceIdentifier(context: Context): String {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        if (!androidId.isNullOrBlank()) return "android-$androidId"
        return "android-${Build.FINGERPRINT.hashCode()}"
    }

    fun buildHardwareInfo(context: Context): JSONObject {
        return collectHardwareInfo {
            firstNonUnknown(readDeviceSerial(), Build.SERIAL, getSystemProperty("ro.serialno"))
        }
    }

    @SuppressLint("MissingPermission")
    private fun readDeviceSerial(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return try {
            Build.getSerial()
        } catch (_: SecurityException) {
            null
        }
    }

    /** The device's keyguard state, reported as the dashboard's "Passcode set"
     * vital. KeyguardManager covers every user of the device; the two
     * DevicePolicyManager checks are the device-owner / profile-owner signal
     * that a managed device has its screen lock set by policy, which some OEM
     * builds don't reflect in the keyguard state. */
    private fun isDeviceSecure(context: Context): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return keyguard.isDeviceSecure || keyguard.isKeyguardSecure
    }

    /** USB debugging, read from the global settings table. A device owner
     * can't grant itself this, and ADB toggling is exactly what an admin
     * watching this vital cares about. */
    private fun isAdbEnabled(context: Context): Boolean =
        try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        } catch (e: Exception) {
            Log.w(TAG, "could not read ADB_ENABLED", e)
            false
        }

    /**
     * Reads a system property via the `getprop` binary. Build.SERIAL and
     * Build.BOOTLOADER return "unknown" on Android 10+ for non-system apps, and
     * the carrier name can be empty even with a SIM, so the properties are the
     * fallback that actually has the value on real hardware.
     */
    private fun getSystemProperty(key: String): String {
        // Use the absolute path: Runtime.exec() with a bare command name does
        // not resolve on Android 6+ because the app's PATH omits /system/bin,
        // so "getprop" alone is not found and every fallback silently returns "".
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("/system/bin/getprop", key))
            process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * Picks the first value that is present and not the "unknown" placeholder
     * Android returns for Build.SERIAL / Build.BOOTLOADER on Android 10+.
     */
    private fun firstNonUnknown(vararg values: String?): String {
        for (value in values) {
            if (!value.isNullOrBlank() && value != "unknown") return value
        }
        return "unknown"
    }

    /**
     * Google's risk assessment is only available through Play services /
     * AMAPI, so a DPC without either derives an equivalent verdict from what
     * it can read itself. Root is treated as a compromise (a rooted device can
     * defeat the policies this vital is meant to attest to), and a device
     * without a screen lock or with USB debugging left on as at-risk. Reported
     * through the same enum AMAPI uses, so the dashboard labels it the same
     * way.
     */
    private fun buildSecurityPosture(context: Context, isDeviceSecure: Boolean, adbEnabled: Boolean): String {
        val isRooted = isProbablyRooted(context)
        return when {
            isRooted -> "POTENTIALLY_COMPROMISED"
            !isDeviceSecure || adbEnabled -> "AT_RISK"
            else -> "SECURE"
        }
    }

    /** A heuristic, deliberately: `su` on a few well-known paths, or a build
     * tagged test-keys/eng. A false positive costs an admin a look at a device
     * that turns out to be fine, and a false negative would claim a rooted
     * device is secure, so this errs toward reporting what it finds.
     *
     * An emulator is the exception: its build is always tagged test-keys and it
     * usually ships a debug `su`, so both signals fire on every test device and
     * mean nothing. A compromised-looking emulator helps no one, and would
     * train admins to ignore the vital on real devices too. */
    private fun isProbablyRooted(context: Context): Boolean {
        return try {
            if (isEmulator()) return false
            val tags = Build.TAGS ?: ""
            if (tags.contains("test-keys") || tags.contains("dev-keys") || tags.contains("eng")) {
                return true
            }
            listOf(
                "/system/app/Superuser.apk",
                "/sbin/su",
                "/system/bin/su",
                "/system/xbin/su",
                "/data/local/xbin/su",
                "/data/local/bin/su",
                "/su/bin/su",
            ).any { File(it).exists() }
        } catch (e: Exception) {
            Log.w(TAG, "root check failed", e)
            false
        }
    }

    private fun isEmulator(): Boolean {
        val fingerprint = Build.FINGERPRINT ?: ""
        val model = Build.MODEL ?: ""
        val product = Build.PRODUCT ?: ""
        return fingerprint.startsWith("generic") ||
            fingerprint.startsWith("unknown") ||
            fingerprint.contains("vbox") ||
            fingerprint.contains("emulator", ignoreCase = true) ||
            model.contains("Emulator", ignoreCase = true) ||
            model.contains("Android SDK built for", ignoreCase = true) ||
            product.contains("sdk", ignoreCase = true) ||
            product.contains("emulator", ignoreCase = true) ||
            Build.HARDWARE.contains("goldfish", ignoreCase = true) ||
            Build.HARDWARE.contains("ranchu", ignoreCase = true)
    }

    fun buildOsInfo(context: Context): JSONObject {
        val memoryInfo = openMemoryInventory(context)
        val storage = openStorageInventory(context)
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val encryptionStatus = when (dpm.storageEncryptionStatus) {
            DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE,
            DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE_DEFAULT_KEY,
            DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE_PER_USER -> "ACTIVE"
            DevicePolicyManager.ENCRYPTION_STATUS_INACTIVE -> "INACTIVE"
            DevicePolicyManager.ENCRYPTION_STATUS_UNSUPPORTED -> "UNSUPPORTED"
            else -> "ENCRYPTION_STATUS_UNSPECIFIED"
        }
        val secure = isDeviceSecure(context)
        val adbEnabled = isAdbEnabled(context)
        val telephony = collectTelephonyInfo(context, ::getSystemProperty) { first, second ->
            firstNonUnknown(first, second)
        }
        return JSONObject().apply {
            collectOsVersionFields(this)
            put("build_fingerprint", Build.FINGERPRINT)
            put("bootloader_version", firstNonUnknown(Build.BOOTLOADER, getSystemProperty("ro.boot.bootloader")))
            put("device_kernel_version", safeGet(System.getProperty("os.version")))
            put("encryption_status", encryptionStatus)
            put("ram", memoryInfo.ram())
            put("total_storage", storage.totalStorage())
            put("remaining_storage", storage.remainingStorage())
            put("is_device_secure", secure)
            put("passcode_protected", secure)
            put("adb_enabled", adbEnabled)
            put("security_posture", buildSecurityPosture(context, secure, adbEnabled))
            if (telephony.length() > 0) {
                put("telephony_infos", JSONArray().put(telephony))
            }
            put("battery", collectBatteryInfo(context))
            put("network", collectNetworkInfo(context))
            val identity = com.fleet.dpc.feature.inventory.collectNetworkIdentity(context, dpm, adminComponent(context))
            identity.keys().forEach { key -> put(key, identity.get(key)) }
            enrichOsVitals(context, dpm, telephony, this)
        }
    }

    /**
     * Whether the "All files access" grant is actually held.
     *
     * Distinct from holding the permission in the manifest, which only means the
     * app is *allowed* to ask. Since Android 11 shared storage is scoped and
     * File.listFiles() returns nothing without this grant, so a device without it
     * looks exactly like a device with no files on it.
     *
     * Being device owner does not confer it, and it cannot be requested at
     * runtime -- the user has to switch it on in Settings, or adb has to set the
     * appop. That is why it is worth reporting rather than assuming.
     */
    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

    /**
     * Appends Device Owner OS vitals (system_update_status, stable boot time,
     * ro.bootloader fallback, and top-level IMEI) without altering the core
     * buildOsInfo field ordering pinned by characterization tests.
     */
    private fun enrichOsVitals(
        context: Context,
        dpm: DevicePolicyManager,
        telephony: JSONObject,
        target: JSONObject,
    ) {
        if (target.optString("bootloader_version", "").equals("unknown", ignoreCase = true)) {
            val altBootloader = getSystemProperty("ro.bootloader")
            if (altBootloader.isNotBlank() && !altBootloader.equals("unknown", ignoreCase = true)) {
                target.put("bootloader_version", altBootloader)
            }
        }
        val systemUpdateStatus = collectSystemUpdateStatus(context, dpm)
        if (systemUpdateStatus.isNotEmpty()) {
            target.put("system_update_status", systemUpdateStatus)
        }
        val bootTimeEpochSec = stableBootTimeEpochSec()
        if (bootTimeEpochSec > 0L) {
            target.put("boot_time_epoch_sec", bootTimeEpochSec)
        }
        val imei = telephony.optString("imei", "").trim()
        if (imei.isNotEmpty() && !imei.equals("unknown", ignoreCase = true)) {
            target.put("imei", imei)
        }
    }

    /**
     * Queries DevicePolicyManager.getPendingSystemUpdate (Device Owner, API 26+)
     * and maps the result to Fleet's AMAPI-compatible SystemUpdateStatus enum.
     */
    private fun collectSystemUpdateStatus(context: Context, dpm: DevicePolicyManager): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return ""
        if (!dpm.isDeviceOwnerApp(context.packageName)) return ""
        return try {
            val pending = dpm.getPendingSystemUpdate(adminComponent(context))
            when {
                pending == null -> "UP_TO_DATE"
                pending.securityPatchState == SystemUpdateInfo.SECURITY_PATCH_STATE_TRUE -> "SECURITY_UPDATE_AVAILABLE"
                pending.securityPatchState == SystemUpdateInfo.SECURITY_PATCH_STATE_FALSE -> "OS_UPDATE_AVAILABLE"
                else -> "UNKNOWN_UPDATE_AVAILABLE"
            }
        } catch (_: SecurityException) {
            ""
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Computes the device boot timestamp rounded to the nearest minute so minor
     * NTP jitter never churns inventory delta hashes between actual reboots.
     */
    private fun stableBootTimeEpochSec(): Long {
        val elapsedMs = SystemClock.elapsedRealtime()
        if (elapsedMs <= 0L) return 0L
        val bootMs = System.currentTimeMillis() - elapsedMs
        // Sanity floor: 2020-01-01T00:00:00Z
        if (bootMs < 1_577_836_800_000L) return 0L
        return ((bootMs + 30_000L) / 60_000L) * 60L
    }

    fun buildCapabilities(context: Context): JSONObject {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val isDeviceOwner = dpm.isDeviceOwnerApp(context.packageName)
        // Read through ensureProvisioned so the token exists by the time it is
        // reported, and so a device that has lost its token gets a new one on
        // the same check. Reporting the state here is what lets the dashboard
        // distinguish "ready" from "waiting on the user" without an admin having
        // to press a button to find out.
        val passcode = if (isDeviceOwner) {
            PasswordToken.ensureProvisioned(context, dpm, adminComponent(context))
        } else {
            null
        }
        // Probed once here and reported below as three separate facts rather
        // than one, because they go wrong independently: an SDK too old to
        // capture, a policy that forbids capture, and a service nobody has
        // switched on are three different problems with three different fixes,
        // and collapsing them is how a device ends up advertising a screen it
        // can never produce.
        val remote = Capabilities.remoteCapabilities(
            sdkInt = Build.VERSION.SDK_INT,
            accessibilityEnabled = isAccessibilityEnabled(context),
            screenCaptureDisabledByPolicy = isScreenCaptureDisabledByPolicy(context, dpm),
        )
        return JSONObject().apply {
            put("device_owner", isDeviceOwner)
            put("profile_owner", dpm.isProfileOwnerApp(context.packageName))
            put("application_management", isDeviceOwner)
            put("runtime_permission_management", isDeviceOwner)
            put("notification_access", isNotificationAccessGranted(context))
            // Probed rather than assumed. It is trivially true at the current
            // minSdk, since the listener API predates it by years, but a
            // capability reported as a constant is a capability nobody is
            // checking -- which is what the hardcoded remote_screen claim was,
            // until it was replaced with a probe.
            put("notification_access_supported", NotificationMonitor.isSupported())
            // Whether shared storage can actually be enumerated.
            //
            // Reported separately from notification_access because the two fail
            // in the same visible way -- a feature that looks installed and does
            // nothing -- but for opposite reasons: notification access is a
            // runtime permission the user can be prompted for, while "All files
            // access" is a special appop grant that has to be switched on in
            // Settings and cannot be requested at runtime. Without this the
            // Files tab has no way to tell "the device has no files" from "the
            // device has not granted file access", and shows an empty folder for
            // both.
            put("all_files_access", hasAllFilesAccess())
            // `accessibility` is the original name for this fact and is what the
            // existing dashboard row reads; `accessibility_enabled` is the name
            // the rest of the remote subsystem uses. Same value, two keys, so
            // neither the old row nor the new consumer has to be changed in the
            // same step as the probe itself.
            put("accessibility", remote.accessibilityEnabled)
            put("usage_access", isUsageAccessGranted(context))
            // Every remote key comes from the probe in one block rather than
            // being written here, so the name on the wire and the fact that
            // decides it cannot drift apart -- which is exactly how remote_screen
            // ended up as a literal `true` detached from any check. The three
            // facts, and why a device that can be driven but not seen must still
            // count as partly supported, are documented in Capabilities.
            val remoteJson = Capabilities.remoteCapabilityJson(remote)
            remoteJson.keys().forEach { key -> put(key, remoteJson.get(key)) }
            put("kiosk_management", isDeviceOwner && Build.VERSION.SDK_INT >= 28)
            put("network_management", isDeviceOwner)
            put("telephony", hasTelephony(context))
            put("passcode_management", passcode?.supported == true)
            put("passcode_set", passcode?.deviceSecure == true)
            put("passcode_token_stored", passcode?.tokenStored == true)
            // The distinction the dashboard needs: a stored token that Android
            // will not yet honour means set/change/clear will be refused until
            // the user confirms their current passcode once.
            put("passcode_token_active", passcode?.tokenActive == true)
            put("passcode_managed_by_fleet", passcode?.setByFleet == true)
            // The reason, in words, when passcode commands cannot run. Null when
            // they can, so its absence is itself the signal.
            put("passcode_blocked_reason", passcode?.blockedReason ?: JSONObject.NULL)
            // A blocked reason is not always a dead end. A token that is merely
            // waiting on the user still leaves the direct reset route open, so
            // the dashboard must be told whether it is worth sending the command
            // at all, rather than inferring it from the presence of a reason.
            put("passcode_commands_possible", passcode?.commandPossible == true)
            // When the platform was last handed a reset token. Android activates
            // a pending token when the user enters their credential *after* this
            // moment, so without it "I unlocked it and it still did not work"
            // cannot be told apart from unlocking it before the token existed --
            // which re-enrolling guarantees, because enrolling issues a new one.
            put(
                "passcode_token_set_at",
                passcodeTokenSetAtJsonValue(passcode?.tokenSetAt),
            )
            // Whether the keyguard is up right now, as opposed to whether a
            // credential exists at all. The two are independent: a device can
            // have a PIN and be sitting unlocked, or have none and be locked
            // behind a swipe. It is what makes the result of an unlock
            // verifiable from the dashboard instead of by standing at the device.
            put("keyguard_locked", isKeyguardLocked(context))
            // What the device is actually enforcing right now. Reporting it is
            // the difference between an admin who knows their PIN needs a symbol
            // and one who is guessing: a refused passcode names the requirement
            // but not the rest of the policy, so the next attempt is a guess
            // unless the whole picture is on the page.
            put("password_policy", passwordPolicyJson(context))
        }
    }

    /**
     * Whether the user has granted this app notification access.
     *
     * The enabled-listeners setting is a colon-separated list of flattened
     * component names, so it is split and each entry parsed rather than
     * substring-matched on the package name. A substring match reports access for
     * any package whose name *starts with* this one, so a com.fleet.dpc.other
     * installed on the device would make Fleet claim notification monitoring it
     * does not have.
     */
    private fun isNotificationAccessGranted(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ) ?: return false
        return enabled.split(':').any { entry ->
            val component = ComponentName.unflattenFromString(entry)
            component != null && component.packageName == context.packageName
        }
    }

    private fun isKeyguardLocked(context: Context): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return keyguard?.isKeyguardLocked == true
    }

    /**
     * The device owner's current password requirements, as the device itself
     * reports them. Read with the device owner this app is, so the values are
     * the ones a passcode would be judged against.
     */
    private fun passwordPolicyJson(context: Context): JSONObject {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return JSONObject()
        val admin = adminComponent(context)
        val policy = runCatching { PasswordPolicy.read(dpm, admin) }
            .onFailure { Log.w("EnrollmentWorker", "could not read the password policy", it) }
            .getOrNull() ?: return JSONObject()
        return JSONObject().apply {
            put("quality", PasswordPolicy.qualityName(policy.quality))
            put("min_length", policy.minLength)
            put("min_digits", policy.minNumeric)
            put("min_letters", policy.minLetters)
            put("min_symbols", policy.minSymbols)
            put("min_non_letter", policy.minNonLetter)
            put("min_uppercase", policy.minUpperCase)
            put("min_lowercase", policy.minLowerCase)
        }
    }

    /**
     * Whether our own accessibility service has been switched on.
     *
     * The settings string is parsed rather than substring-matched -- see
     * [Capabilities.accessibilityServiceEnabled] for why the old
     * `contains(packageName)` answered yes to services that were not ours.
     *
     * Returns false if the setting cannot be read. A capability probe must never
     * be able to throw: this runs on every heartbeat, and failing one is failing
     * the whole report over a question that has an obvious default answer.
     */
    private fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull()
        return Capabilities.accessibilityServiceEnabled(enabled, context.packageName)
    }

    /**
     * Whether device policy currently forbids capturing this device's screen.
     *
     * Read through [DevicePolicyManager.getScreenCaptureDisabled] with our own
     * admin component: on a fully managed device that is the only administrator,
     * so what it reports is the state of the device. It needs owner rights to
     * answer at all, and on a device that has not been provisioned the call can
     * be refused -- hence runCatching with a default of "not disabled".
     *
     * Getting that default wrong in the permissive direction is the safe one: it
     * means we claim capture works, the session starts, and the runtime
     * screenshot error is what actually surfaces the problem -- as a named
     * failure rather than as a capability that silently says no and leaves the
     * dashboard with no idea why.
     */
    private fun isScreenCaptureDisabledByPolicy(
        context: Context,
        dpm: DevicePolicyManager,
    ): Boolean = runCatching {
        dpm.getScreenCaptureDisabled(adminComponent(context))
    }.getOrDefault(false)

    private fun isUsageAccessGranted(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager ?: return false
        val mode = appOps.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName)
        return mode == android.app.AppOpsManager.MODE_ALLOWED
    }

    private fun hasTelephony(context: Context): Boolean {
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    }

    fun buildAppInventory(context: Context): JSONObject {
        val apps = JSONArray()
        val managedPackages = DpcConfig.installedPackages(context).entries.associate { (catalog, installed) ->
            installed to catalog
        }
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = adminComponent(context)
        // The device-reportable app state is only readable when the DPC actually
        // holds owner rights. On a device that is not (yet) provisioned the
        // DPM queries below throw, so probing is skipped entirely rather than
        // reporting every app as enabled/visible when nothing was actually read.
        val canReadAppState = isDeviceOwner(context) || dpm.isProfileOwnerApp(context.packageName)

        // MATCH_DISABLED_COMPONENTS is required here. Hiding an app disables its
        // launcher activity, and a package with no enabled launcher activity is
        // NOT returned by a flags=0 query -- so a hidden app dropped out of the
        // inventory entirely and vanished from the dashboard, leaving no way to
        // find it and unhide it again. MATCH_UNINSTALLED_PACKAGES is included
        // for the same reason on OEM builds that filter more aggressively.
        val inventoryFlags = PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_UNINSTALLED_PACKAGES
        (context.packageManager.getInstalledApplications(inventoryFlags) ?: emptyList()).forEach { app ->
            val packageInfo = try {
                // GET_PERMISSIONS is required, not optional. PackageInfo only
                // populates requestedPermissions when this flag is set, so
                // asking with flags=0 yields a null permission list on Android
                // 13+ and every app looks like it declares no permissions.
                context.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
            } catch (_: Exception) {
                null
            }
            // An app the DPC hid is still installed and still occupies storage;
            // it is only invisible to the user. It used to be skipped here
            // entirely, which meant the dashboard could never show a hidden app
            // as hidden -- the row simply vanished, so an admin had no way to
            // find it again. It is now reported with hidden=true, which is the
            // state the dashboard needs to offer "unhide".
            val hidden = DpcConfig.isRemoved(context, app.packageName) ||
                (canReadAppState && dpm.isApplicationHidden(admin, app.packageName))
            apps.put(JSONObject().apply {
                put("package_name", app.packageName)
                put("display_name", safeGet(context.packageManager.getApplicationLabel(app).toString()))
                put("version_name", safeGet(packageInfo?.versionName))
                managedPackages[app.packageName]?.let { catalogPackageName ->
                    put("managed_by_fleet", true)
                    put("catalog_package_name", catalogPackageName)
                }
                if (packageInfo != null) {
                    val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        packageInfo.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        packageInfo.versionCode.toLong()
                    }
                    put("version_code", versionCode)
                }
                // The runtime permissions this app declares, so the dashboard can
                // offer a per-permission grant/deny/reset control instead of
                // making the admin guess which permissions the app supports.
                // Only runtime-grantable permissions are reported: install-time
                // ones such as INTERNET are always granted and are not per-app
                // manageable, so listing them would be pure noise.
                // requestedPermissions is null for apps that declare none.
                val requestedPermissions = packageInfo?.requestedPermissions
                    ?.filter { isRuntimePermission(context, it) }
                if (!requestedPermissions.isNullOrEmpty()) {
                    val perms = JSONArray()
                    requestedPermissions.forEach { perms.put(it) }
                    put("requested_permissions", perms)
                    // The CURRENT grant state of each declared permission, so
                    // the dashboard can show the admin what is actually allowed
                    // on the device right now (camera allowed, notifications
                    // not) instead of only offering a control to change it.
                    val states = JSONObject()
                    requestedPermissions.forEach { perm ->
                        states.put(perm, permissionStateOf(context, app.packageName, perm))
                    }
                    put("permission_states", states)
                }
                if (canReadAppState) {
                    // Always emitted, including when false. A missing key and an
                    // explicit false mean different things to the dashboard:
                    // absent means "this build did not report it", false means
                    // "the device says this app is off".
                    put("hidden", hidden)
                    // PackageManager's enabled-setting API is public, so this
                    // needs no reflection into a non-SDK interface. Using the
                    // hidden DevicePolicyManager equivalent returned null on
                    // Android 14, which is why every app omitted `enabled` and
                    // the dashboard showed the state as unknown.
                    val enabledSetting = runCatching {
                        context.packageManager.getApplicationEnabledSetting(app.packageName)
                    }.getOrNull()
                    if (enabledSetting == null) {
                        android.util.Log.w(
                            "FleetDpc",
                            "enabled state unreadable for ${app.packageName} " +
                                "(isDeviceOwner=${isDeviceOwner(context)}, " +
                                "isProfileOwner=${dpm.isProfileOwnerApp(context.packageName)})",
                        )
                    }
                    enabledSetting?.let { setting ->
                        put(
                            "enabled",
                            setting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                                setting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                        )
                    }
                    // isAppSuspended has no public PackageManager equivalent on
                    // all supported versions. ApplicationInfo.flags carries the
                    // frozen state, so read the flag directly instead of reflecting.
                    // Android marks a suspended app with FLAG_SUSPENDED since API 24.
                    val suspended = runCatching {
                        val info = context.packageManager.getApplicationInfo(
                            app.packageName,
                            PackageManager.MATCH_DISABLED_COMPONENTS or
                                PackageManager.MATCH_UNINSTALLED_PACKAGES,
                        )
                        (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
                    }.getOrNull()
                    if (suspended == null) {
                        android.util.Log.w("FleetDpc", "suspended state unreadable for ${app.packageName}")
                    }
                    suspended?.let { put("suspended", it) }
                }
            })
        }
        return JSONObject().put("apps", apps)
    }

    private fun safeGet(value: String?): String = value ?: ""

    /**
     * Whether a permission is one the user can grant or revoke at runtime.
     *
     * PackageInfo.requestedPermissions also lists install-time ("normal")
     * permissions such as INTERNET, which are granted automatically and are
     * not something an admin manages per app. Reporting those would bury the
     * handful of permissions that actually matter (camera, location,
     * notifications) under a wall of entries that can never change.
     */
    private fun isRuntimePermission(context: Context, permission: String): Boolean {
        val info = try {
            context.packageManager.getPermissionInfo(permission, 0)
        } catch (_: Exception) {
            return false
        }
        val base = info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        // A dangerous base level is what makes a permission grantable or
        // revocable at runtime. PROTECTION_FLAG_RUNTIME_ONLY is the explicit
        // form of the same statement on newer platforms; either satisfies the
        // test, so an app is not reported as permissionless just because the
        // platform describes the same permission differently.
        return base == PermissionInfo.PROTECTION_DANGEROUS ||
            (info.protectionLevel and PermissionInfo.PROTECTION_FLAG_RUNTIME_ONLY) != 0
    }

    /**
     * The permission's current grant state as the dashboard should show it:
     * "granted", "denied", or "unknown" when the platform would not answer.
     */
    private fun permissionStateOf(context: Context, packageName: String, permission: String): String {
        return try {
            when (context.packageManager.checkPermission(permission, packageName)) {
                PackageManager.PERMISSION_GRANTED -> "granted"
                PackageManager.PERMISSION_DENIED -> "denied"
                else -> "unknown"
            }
        } catch (e: Exception) {
            Log.w(TAG, "permission state unreadable for $packageName/$permission", e)
            "unknown"
        }
    }
}
