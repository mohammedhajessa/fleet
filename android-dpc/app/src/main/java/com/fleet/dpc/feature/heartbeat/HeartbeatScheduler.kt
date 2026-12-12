package com.fleet.dpc.feature.heartbeat

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Arms the watchdog that keeps the reporting loop alive.
 *
 * The 15-second cadence lives in [HeartbeatService], not here. What this schedules
 * is a low-frequency check that the service is running, because `setAndAllowWhileIdle`
 * cannot carry a 15-second interval: it is inexact, so Android defers it for minutes
 * and throttles it to roughly one delivery per quarter hour in Doze. Treating it as
 * the heartbeat meant a device reported roughly every fifteen minutes at best, and
 * not at all whenever the foreground-service start it depended on was refused --
 * which Android does for any start originating in the background.
 */
object HeartbeatScheduler {

    /**
     * How often the watchdog looks for a dead reporting loop.
     *
     * Recover sooner while Android permits it. In Doze this is still inexact and
     * may be deferred for many minutes; it is not an exact low-latency guarantee.
     */
    const val WATCHDOG_INTERVAL_SECONDS = 60

    fun start(context: Context, intervalSeconds: Int = WATCHDOG_INTERVAL_SECONDS) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = alarmPendingIntent(context)
        am.cancel(pi)
        val trigger = SystemClock.elapsedRealtime() + intervalSeconds * 1000L
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pi)
    }

    /**
     * Starts reporting, and arms the watchdog alongside it.
     *
     * Meant to be called from the foreground -- during enrollment, or when the app
     * is opened -- because that is the only situation Android permits a foreground
     * service to be started in. Calling it from a background component is fine too:
     * the start is allowed to fail, and the watchdog still guarantees that one
     * heartbeat is attempted per alarm.
     */
    fun startReporting(context: Context) {
        try {
            val service = Intent(context, HeartbeatService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service)
            } else {
                context.startService(service)
            }
        } catch (error: Exception) {
            Log.w(
                TAG,
                "could not start the reporting service (${error.javaClass.simpleName}); " +
                    "the watchdog will still report and retry",
                error,
            )
        }
        start(context)
    }

    fun dispose(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(alarmPendingIntent(context))
        context.stopService(Intent(context, HeartbeatService::class.java))
    }

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, HeartbeatAlarmReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private const val TAG = "FleetDpc"
}
