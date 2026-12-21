package com.fleet.dpc.feature.heartbeat

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.devicepolicy.FleetDeviceAdminReceiver
import com.fleet.dpc.feature.devicepolicy.OwnerUserRestrictions
import com.fleet.dpc.feature.devicepolicy.configureAppInstallation
import com.fleet.dpc.feature.heartbeat.Heartbeat
import com.fleet.dpc.feature.heartbeat.HeartbeatScheduler

/**
 * Backstop that makes sure the reporting loop is alive.
 *
 * The loop itself lives in [HeartbeatService] and does not need this. This exists
 * for the cases where the service is not running: the app was force-stopped,
 * the platform declined to restart it, or the device was rebooted into a state
 * where the sticky restart did not happen.
 *
 * Two things happen here, and the order matters. The heartbeat is attempted
 * directly, because a receiver that has called `goAsync` is allowed to do its own
 * work and does not need a service to do it -- so one report is guaranteed even in
 * the case where starting a service is impossible. Only then is the long-running
 * service asked to start, and that ask is allowed to fail: Android refuses
 * foreground-service starts from the background, and the resulting exception was
 * previously uncaught, which took the whole process down mid-broadcast.
 */
class HeartbeatAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == CommandExecutor.ACTION_WIPE) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            dpm.wipeData(0)
            return
        }
        if (intent.action == CommandExecutor.ACTION_REBOOT) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            if (!dpm.isDeviceOwnerApp(context.packageName)) {
                android.util.Log.w("FleetDpc", "scheduled reboot skipped: not device owner")
                return
            }
            dpm.reboot(ComponentName(context, FleetDeviceAdminReceiver::class.java))
            return
        }
        if (!DpcConfig.isEnrolled(context)) return

        // Re-arm before doing anything else, because this alarm is the only thing
        // that recovers a reporting loop which has died.
        //
        // It used to be re-armed by the heartbeat loop on every cycle. When the
        // loop moved into a long-running service that responsibility was dropped,
        // which quietly turned the watchdog into a single-shot: one alarm was armed
        // when reporting started, it fired, and nothing ever armed another. The
        // device then reported once more and then never again, with no error
        // anywhere -- indistinguishable from a network fault.
        //
        // Re-arming from inside the receiver makes the watchdog self-sustaining.
        // It is deliberately done first and synchronously: starting the service
        // below is allowed to fail, and that failure must not also cost the next
        // wake-up.
        HeartbeatScheduler.start(context)

        // The foreground loop owns scheduling/backoff; do not bypass its stagger.
        if (HeartbeatService.loopActive) return

        // Report from the receiver's own thread, which needs no service.
        val pending = goAsync()
        Thread {
            try {
                if (Heartbeat.configured(context)) Heartbeat.runOnce(context)
            } catch (error: Throwable) {
                Log.w(TAG, "watchdog heartbeat failed (${error.javaClass.simpleName})")
            } finally {
                runCatching { pending.finish() }
            }
        }.start()

        // Then try to get the long-running loop back. Failing here is survivable.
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
                "could not start the reporting service from the background " +
                    "(${error.javaClass.simpleName}); the watchdog will try again",
                error,
            )
        }
    }

    private companion object {
        private const val TAG = "FleetDpc"
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!DpcConfig.isEnrolled(context)) return
        OwnerUserRestrictions.enforce(context)
        configureAppInstallation(context)
        // A temporary session never survives reboot. Persistent policy is repaired locally.
        val pending = goAsync()
        Thread {
            try {
                com.fleet.dpc.feature.devicepolicy.AndroidKiosk.recover(context, intent.action == Intent.ACTION_BOOT_COMPLETED)
            } finally { pending.finish() }
        }.start()
        HeartbeatScheduler.startReporting(context)
    }
}
