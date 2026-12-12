package com.fleet.dpc.feature.commands

import android.content.Context
import android.util.Log
import com.fleet.dpc.feature.notifications.NotificationDismissOutcome
import com.fleet.dpc.feature.notifications.NotificationMonitor
import org.json.JSONObject

/** Only the listener action and success log needed by this command; no listener lifetime is moved. */
internal interface NotificationDismissal {
    fun dismiss(key: String): NotificationDismissOutcome
    fun logSuccess(eventId: String)
}

internal class DismissNotificationCommandHandler(private val dismissal: NotificationDismissal) : CommandHandler {
    override fun execute(payload: JSONObject, uuid: String) {
        val key = payload.optString("notification_key")
        val eventId = payload.optString("event_id")

        val outcome = dismissal.dismiss(key)
        val failure = dismissalFailure(outcome)
        if (failure != null) {
            error("${failure.ifEmpty { "the dismissal did not happen" }} (notification $eventId)")
        }
        dismissal.logSuccess(eventId)
    }

    companion object {
        /** Preserve the existing outcome-to-error wording, including its distinction from success. */
        fun dismissalFailure(outcome: NotificationDismissOutcome): String? = when (outcome) {
            NotificationDismissOutcome.CANCELLED -> null
            NotificationDismissOutcome.NOT_FOUND ->
                "that notification is no longer active on the device; it expired or was " +
                    "dismissed there already"
            NotificationDismissOutcome.ACCESS_NOT_GRANTED ->
                "notification access is not enabled on this device, so Fleet cannot " +
                    "dismiss its notifications. Enable it in Android Settings, under " +
                    "Notification access"
        }
    }
}

/** The existing static NotificationMonitor selects its own active service; this adapter does not retain one. */
internal class AndroidNotificationDismissal(private val context: Context) : NotificationDismissal {
    override fun dismiss(key: String): NotificationDismissOutcome = NotificationMonitor.dismissNotification(key)

    override fun logSuccess(eventId: String) {
        Log.w("CommandExecutor", "dismissNotification: cancelled notification $eventId on $context")
    }
}
