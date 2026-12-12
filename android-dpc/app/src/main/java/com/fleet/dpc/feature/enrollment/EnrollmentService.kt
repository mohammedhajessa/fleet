package com.fleet.dpc.feature.enrollment

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.fleet.dpc.feature.enrollment.EnrollmentWorker
import com.fleet.dpc.feature.heartbeat.HeartbeatScheduler

/**
 * Foreground service that performs device enrollment.
 *
 * On Android O and later the service runs in the foreground with an enrollment
 * notification. Missing intent extras stop the service without enrolling; a
 * successful enrollment starts heartbeat reporting.
 */
class EnrollmentService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Fleet enrollment", NotificationManager.IMPORTANCE_LOW),
            )
            startForeground(
                NOTIFICATION_ID,
                Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("Fleet DPC")
                    .setContentText("Enrolling this device")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .build(),
            )
        }
        val serverUrl = intent?.getStringExtra(EXTRA_SERVER_URL) ?: return START_NOT_STICKY
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: return START_NOT_STICKY
        val assignmentTo = intent.getStringExtra(EXTRA_ASSIGNMENT_TO) ?: return START_NOT_STICKY
        val mode = intent.getStringExtra(EXTRA_MODE) ?: return START_NOT_STICKY
        EnrollmentWorker.enroll(this, serverUrl, token, assignmentTo, mode) { success, _ ->
            if (success) HeartbeatScheduler.startReporting(this)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "fleet_dpc_enrollment"
        private const val NOTIFICATION_ID = 2
        private const val EXTRA_SERVER_URL = "server_url"
        private const val EXTRA_TOKEN = "token"
        private const val EXTRA_ASSIGNMENT_TO = "assignment_to"
        private const val EXTRA_MODE = "mode"

        /** Starts the service, using `startForegroundService` on Android O and later. */
        fun start(
            context: Context,
            serverUrl: String,
            token: String,
            assignmentTo: String,
            mode: String,
        ) {
            val intent = Intent(context, EnrollmentService::class.java)
                .putExtra(EXTRA_SERVER_URL, serverUrl)
                .putExtra(EXTRA_TOKEN, token)
                .putExtra(EXTRA_ASSIGNMENT_TO, assignmentTo)
                .putExtra(EXTRA_MODE, mode)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
