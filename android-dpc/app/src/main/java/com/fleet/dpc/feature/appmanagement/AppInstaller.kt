package com.fleet.dpc.feature.appmanagement

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.UserManager
import android.util.Log
import com.fleet.dpc.core.persistence.DpcConfig
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object AppInstaller {

    fun policyKeepsHidden(context: Context, packageName: String): Boolean =
        listOf("fleetDpcBrowserPolicy", "fleetDpcAppInstallationPolicy").any { field ->
            val journal = org.json.JSONArray(DpcConfig.applicationPolicyJournal(context, field) ?: "[]")
            (0 until journal.length()).any {
                val control = journal.getJSONObject(it)
                control.optString("kind") == "hidden" && control.optString("target") == packageName && control.optBoolean("desired")
            }
        }

    /** Never clear a security restriction to sneak a managed install through. */
    fun requireInstallationAllowed(context: Context) {
        check(DpcConfig.managedInstallationsEnabled(context)) { "Fleet managed installations are disabled by configuration policy; reverse policy over heartbeat first" }
        val users = context.getSystemService(Context.USER_SERVICE) as UserManager
        check(!users.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS)) {
            "Android DISALLOW_INSTALL_APPS blocks installation, including Fleet; no administrator exemption is assumed"
        }
    }

    fun requireUninstallationAllowed(context: Context, packageName: String) {
        val users = context.getSystemService(Context.USER_SERVICE) as UserManager
        check(!users.hasUserRestriction(UserManager.DISALLOW_UNINSTALL_APPS)) {
            "Android uninstall restriction is active; reverse the policy before Fleet removal"
        }
        val journal = org.json.JSONArray(DpcConfig.applicationPolicyJournal(context, "fleetDpcAppInstallationPolicy") ?: "[]")
        check((0 until journal.length()).none {
            val c = journal.getJSONObject(it)
            c.optString("kind") == "uninstallBlocked" && c.optString("target") == packageName && c.optBoolean("desired")
        }) { "configuration policy blocks uninstall of this package; reverse it before Fleet removal" }
    }

    private val latches = ConcurrentHashMap<Int, InstallSignal>()
    private val operationIds = AtomicInteger(1_000_000)
    private const val REQUEST_CODE = 2009
    private const val INSTALL_TIMEOUT_MS = 30 * 60_000L
    // How long to keep waiting once the system has shown the user the install
    // or uninstall confirmation UI. A real user can take a while to notice and
    // confirm, so this is generous. If it still elapses, the operation is
    // reported as still-pending-user-action instead of wedging the heartbeat
    // forever.
    private const val USER_ACTION_WAIT_MS = 30 * 60_000L
    private const val EXTRA_OPERATION_ID = "com.fleet.dpc.OPERATION_ID"
    private const val TAG = "AppInstaller"

    internal class InstallSignal(val retainForWaiter: Boolean = true) {
        val latch = CountDownLatch(1)
        @Volatile var status = PackageInstaller.STATUS_FAILURE
        @Volatile var failureCode: String? = null
        // True once the system asked the user to confirm the install/uninstall.
        @Volatile var userActionRequested = false

        fun await(installMillis: Long, userMillis: Long): Int {
            var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(installMillis)
            var waitingForUser = false
            while (true) {
                if (latch.count == 0L) return status
                if (userActionRequested && !waitingForUser) {
                    waitingForUser = true
                    deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(userMillis)
                }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return if (userActionRequested) PackageInstaller.STATUS_PENDING_USER_ACTION
                    else PackageInstaller.STATUS_FAILURE
                if (latch.await(minOf(remaining, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS)) return status
            }
        }
    }

    class StatusReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val sessionId = intent.getIntExtra(
                PackageInstaller.EXTRA_SESSION_ID,
                intent.getIntExtra(EXTRA_OPERATION_ID, 0),
            )
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            if (!isFinalStatus(status)) {
                // NOT terminal: the system is asking the user to confirm the
                // install or uninstall. Record that we are waiting on the user
                // and surface the confirmation UI. Do NOT release the latch:
                // the operation stays pending until a terminal status arrives.
                latches[sessionId]?.let { it.userActionRequested = true }
                val confirmationIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmationIntent != null) {
                    confirmationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(confirmationIntent)
                    } catch (e: Exception) {
                        Log.w(TAG, "could not start confirmation activity", e)
                    }
                }
                return
            }
            latches[sessionId]?.let { signal ->
                signal.status = status
                signal.failureCode = installFailureCode(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                signal.latch.countDown()
                if (!signal.retainForWaiter) latches.remove(sessionId, signal)
            }
        }
    }

    // install installs the APK at apkFile for packageName via a
    // PackageInstaller session and blocks until the session completes or the
    // timeout elapses. Returns PackageInstaller.STATUS_SUCCESS on success.
    fun install(context: Context, packageName: String, apkFile: File): Int {
        requireInstallationAllowed(context)
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(apkFile.length())
        val sessionId = installer.createSession(params)
        val signal = InstallSignal()
        latches[sessionId] = signal
        try {
            val session = installer.openSession(sessionId)
            session.use {
                it.openWrite("base.apk", 0, apkFile.length()).use { output ->
                    apkFile.inputStream().use { input -> input.copyTo(output) }
                    it.fsync(output)
                }
                it.commit(commitIntent(context, REQUEST_CODE + sessionId))
            }
        } catch (e: Exception) {
            latches.remove(sessionId)
            runCatching { installer.abandonSession(sessionId) }
            throw e
        }
        val result = awaitSignal(signal, sessionId)
        if (result != PackageInstaller.STATUS_SUCCESS) runCatching { installer.abandonSession(sessionId) }
        if (result != PackageInstaller.STATUS_SUCCESS && signal.failureCode != null) {
            throw AppOperationFailure("Android rejected the APK: ${signal.failureCode} (status $result)")
        }
        return result
    }

    fun archivePackageName(context: Context, apkFile: File): String? =
        context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)?.packageName

    private fun commitIntent(context: Context, requestCode: Int): android.content.IntentSender =
        PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, StatusReceiver::class.java),
            callbackFlags(Build.VERSION.SDK_INT),
        ).intentSender

    internal fun callbackFlags(sdkInt: Int): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or
            if (sdkInt >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0

    internal fun isFinalStatus(status: Int): Boolean =
        status != PackageInstaller.STATUS_PENDING_USER_ACTION

    internal fun installFailureCode(message: String?): String? =
        Regex("\\bINSTALL_(?:FAILED|PARSE_FAILED)_[A-Z0-9_]+\\b").find(message.orEmpty())?.value

    // uninstall removes the work-profile app packageName via PackageInstaller
    // and blocks until it completes or the timeout elapses.
    fun uninstall(context: Context, packageName: String): Int {
        val operationId = startUninstall(context, packageName)
        val signal = latches[operationId] ?: return PackageInstaller.STATUS_FAILURE
        return awaitSignal(signal, operationId)
    }

    // uninstallBestEffort kicks off the removal but does not wait for the
    // outcome: the system may show the user a confirmation and complete the
    // removal later. The StatusReceiver still resolves the operation (and
    // starts the confirmation UI) when the system broadcasts it.
    fun uninstallBestEffort(context: Context, packageName: String) {
        startUninstall(context, packageName, retainForWaiter = false)
    }

    private fun startUninstall(context: Context, packageName: String, retainForWaiter: Boolean = true): Int {
        requireUninstallationAllowed(context, packageName)
        val installer = context.packageManager.packageInstaller
        val signal = InstallSignal(retainForWaiter)
        val operationId = operationIds.getAndIncrement()
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE + operationId,
            Intent(context, StatusReceiver::class.java).putExtra(EXTRA_OPERATION_ID, operationId),
            callbackFlags(Build.VERSION.SDK_INT),
        )
        latches[operationId] = signal
        try { installer.uninstall(packageName, pendingIntent.intentSender) } catch (error: Exception) {
            latches.remove(operationId)
            throw error
        }
        return operationId
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun awaitSignal(signal: InstallSignal, key: Int): Int {
        try {
            return signal.await(INSTALL_TIMEOUT_MS, USER_ACTION_WAIT_MS)
        } finally {
            latches.remove(key)
        }
    }

    const val ERR_TIMEOUT = "install/uninstall timed out"
}
