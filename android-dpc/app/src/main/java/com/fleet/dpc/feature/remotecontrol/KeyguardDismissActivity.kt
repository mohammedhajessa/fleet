package com.fleet.dpc.feature.remotecontrol

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Takes the lock screen down, which Android only permits from an activity the
 * system believes is in front of the user.
 *
 * There is no other route. `DevicePolicyManager.setKeyguardDisabled` was
 * deprecated in API 23 and does nothing on modern Android, and the keyguard
 * manager's dismissal request is tied to a window by construction. So the
 * request is made from a transparent activity that shows nothing at all and
 * finishes the instant the platform answers.
 *
 * The command worker is not the main thread, so it can wait for that answer.
 * It waits with a timeout because the answer is not guaranteed: Android may
 * refuse to start the activity at all where background activity starts are
 * restricted, and a worker blocked forever would stall every command queued
 * behind this one.
 *
 * Nothing here reads or writes a credential, so nothing here can leak one.
 */
class KeyguardDismissActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The request only counts if the system considers the activity to be in
        // front of the user, and on a locked device nothing is. Asking to be
        // shown over the keyguard is what makes the request legitimate, and it
        // is also what lets the transparent window reach the surface at all.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        // Hand the window back to the waiting command, so a request that is
        // never answered can still be closed instead of lingering invisibly.
        synchronized(gate) { pending?.activity = WeakReference(this) }

        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguard.isKeyguardLocked) {
            settle("the lock screen was already down")
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            settle("Android 8 or newer is required to dismiss the lock screen")
            return
        }
        keyguard.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = settle("the lock screen was dismissed")

                // The device refused outright. The usual cause is Android
                // declining to let an app clear a lock screen unattended; on a
                // keyguard with no credential behind it this should not happen,
                // which is why the message says so rather than just "failed".
                override fun onDismissError() = settle(
                    "the lock screen is still showing: Android would not dismiss it",
                )

                override fun onDismissCancelled() =
                    settle("the lock screen is still showing: the request was cancelled")
            },
        )
    }

    private fun settle(outcome: String) {
        synchronized(gate) { pending?.complete(outcome) }
        finish()
    }

    companion object {
        private const val TAG = "KeyguardDismiss"
        private const val TIMEOUT_SECONDS = 15L

        private val gate = Any()

        /**
         * The request in flight, or null. One slot is enough because commands
         * are executed one at a time on a single worker thread, so two
         * dismissals can never be waiting at the same time.
         */
        private var pending: Pending? = null

        /**
         * Asks Android to take the lock screen down and returns, in words,
         * whether it did.
         *
         * It does not throw on failure. The caller has already removed the
         * credential by this point, and whether the screen comes down with it is
         * the platform's decision, not a failure of the request: a device left
         * with no passcode is open to anyone who can swipe it. The outcome is
         * returned to be logged, not to be raised.
         */
        fun dismiss(context: Context): String {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                return "Android 8 or newer is required to dismiss the lock screen"
            }
            val request = Pending()
            synchronized(gate) { pending = request }

            return try {
                context.startActivity(
                    Intent(context, KeyguardDismissActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        // A means to an end, not something the user should be
                        // able to return to afterwards.
                        .addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
                )

                if (request.gate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    request.outcome ?: "Android reported no outcome for the dismissal request"
                } else {
                    Log.w(TAG, "the dismissal request never came back")
                    // Nothing would finish it otherwise, and it would linger as
                    // an invisible window for the life of the process.
                    finishQuietly(request)
                    "Android did not answer the dismissal request"
                }
            } catch (e: Exception) {
                // A background activity start can be refused outright. That is an
                // ordinary outcome to report, not a crash.
                Log.w(TAG, "could not ask Android to dismiss the lock screen", e)
                finishQuietly(request)
                "the dismissal request could not be made: ${e.message}"
            } finally {
                synchronized(gate) { if (pending === request) pending = null }
            }
        }

        private fun finishQuietly(request: Pending) {
            val activity = request.activity?.get() ?: return
            runCatching { activity.runOnUiThread { activity.finish() } }
        }

        private class Pending {
            val gate = CountDownLatch(1)

            @Volatile
            var outcome: String? = null

            @Volatile
            var activity: WeakReference<Activity>? = null

            fun complete(result: String) {
                outcome = result
                gate.countDown()
            }
        }
    }
}
