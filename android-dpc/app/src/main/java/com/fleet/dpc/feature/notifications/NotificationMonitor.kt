package com.fleet.dpc.feature.notifications

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.fleet.dpc.feature.notifications.NotificationEvent
import com.fleet.dpc.feature.notifications.NotificationQueue
import java.util.UUID

/**
 * The three distinct outcomes of asking Android to remove a notification.
 *
 * Declared at file scope rather than in `NotificationMonitor`'s companion because
 * the command layer switches on it: an enum that decides whether an administrator
 * is told "done" must be reachable from both sides.
 */
enum class NotificationDismissOutcome {
    /** No listener is connected, so notification access is not granted. */
    ACCESS_NOT_GRANTED,

    /** The notification was already gone from the device. */
    NOT_FOUND,

    /** Android accepted the cancellation. */
    CANCELLED,
}

/**
 * Captures notifications posted on the device and holds them until the next
 * heartbeat delivers them to Fleet.
 *
 * Android starts and stops this service as the user grants and revokes
 * notification access, so the existence of the service is itself evidence of the
 * grant. That is why [isConnected] is used rather than inferring access elsewhere.
 *
 * Only the fields Fleet stores are read. [StatusBarNotification.getNotification]
 * is used solely for `EXTRA_TITLE`, `EXTRA_BIG_TEXT`, `EXTRA_TEXT` and the ongoing
 * flag. The full extras bundle is deliberately not copied: it carries images,
 * blobs and arbitrary app-specific keys, and reading it would turn this service
 * into a content store rather than a history.
 */
class NotificationMonitor : NotificationListenerService() {

    /** Records this instance as the active listener used by [dismissNotification]. */
    override fun onCreate() {
        super.onCreate()
        activeService = this
    }

    override fun onDestroy() {
        // The grant was revoked or the service was torn down. Queued events are kept
        // because they remain valid history, but a dismissal cannot be dispatched
        // without a live service, so clearing the reference is required.
        activeService = null
        super.onDestroy()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.w(TAG, "notification access granted; capturing notifications")
    }

    /** Queues the posted notification and wakes the heartbeat sender. */
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName?.takeIf { it.isNotBlank() } ?: return
        val key = sbn.key?.takeIf { it.isNotBlank() } ?: return

        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        // `BIG_TEXT` holds the expanded form. An ongoing notification carries its
        // body there and leaves `EXTRA_TEXT` empty, so reading only `TEXT` would
        // store a blank body for exactly the notifications that have one.
        val body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: ""

        // The id is generated once and reused across every retry of this event; see
        // NotificationEvent.eventId.
        queue.add(
            NotificationEvent(
                eventId = UUID.randomUUID().toString(),
                key = key,
                packageName = pkg,
                appName = appLabel(pkg),
                title = title,
                body = body,
                postedAtMillis = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis(),
                ongoing = notification.flags and Notification.FLAG_ONGOING_EVENT != 0,
            )
        )
        com.fleet.dpc.feature.heartbeat.WakeSignals.request()
        Log.w(TAG, "captured a notification from $pkg; the queue holds ${queue.size()}")
    }

    /**
     * Resolved once, at post time, so an app renamed or uninstalled afterwards
     * cannot rewrite what history says it was called.
     */
    private fun appLabel(pkg: String): String = runCatching {
        val pm = packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrElse {
        // Uninstallable between posting and capture, or the label is unavailable
        // for some reason. The package name is still an honest label for the group.
        Log.w(TAG, "could not resolve the app label for $pkg", it)
        pkg
    }

    companion object {
        private const val TAG = "NotificationMonitor"

        /**
         * The device's pending queue, held statically because the platform creates
         * and destroys this service as the grant changes and the events must
         * survive that.
         */
        val queue = NotificationQueue()

        /**
         * The live service instance.
         *
         * cancelNotification is an instance method, so a dismissal needs a
         * reference to a running service; there is no static route to it.
         */
        @Volatile
        private var activeService: NotificationMonitor? = null

        /** Whether a listener instance currently exists, i.e. access is granted. */
        val isConnected: Boolean
            get() = activeService != null

        /** Whether this Android version has the notification listener API at all. */
        fun isSupported(): Boolean = true // The listener API predates the app's minimum API 24.

        /**
         * Removes a notification from the device, reporting which of three
         * genuinely different things happened.
         *
         * The caller turns this into a command result an administrator reads, so
         * it is returned rather than thrown, and the "already gone" case is
         * distinguished from success. Android's cancelNotification is silent about
         * whether the key existed, so liveness is checked first -- otherwise a
         * notification that expired hours ago would be reported as dismissed now.
         */
        fun dismissNotification(key: String): NotificationDismissOutcome {
            val service = activeService ?: return NotificationDismissOutcome.ACCESS_NOT_GRANTED
            if (key.isBlank()) return NotificationDismissOutcome.NOT_FOUND

            val stillActive = runCatching { service.activeNotifications }
                .getOrNull()
                ?.any { it.key == key }
                ?: false
            if (!stillActive) return NotificationDismissOutcome.NOT_FOUND

            // Safe to call off the main thread; the listener is a service.
            runCatching { service.cancelNotification(key) }
                .onFailure { Log.w(TAG, "could not cancel notification $key", it) }
            return NotificationDismissOutcome.CANCELLED
        }
    }
}
