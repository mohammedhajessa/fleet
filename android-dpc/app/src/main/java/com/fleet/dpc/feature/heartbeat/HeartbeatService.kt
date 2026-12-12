package com.fleet.dpc.feature.heartbeat

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.heartbeat.Heartbeat
import com.fleet.dpc.feature.heartbeat.HeartbeatScheduler
import com.fleet.dpc.feature.main.MainActivity
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Keeps reporting in for as long as this device is enrolled.
 *
 * This used to be a one-shot: an alarm fired, the service was started, it posted
 * exactly one heartbeat, and re-armed the alarm on its way out. That design only
 * worked while the app was open, because starting a foreground service from a
 * background broadcast is something Android refuses -- so `onReceive` threw
 * [android.app.ForegroundServiceStartNotAllowedException] and nothing was ever
 * reported once the app was closed. The alarm itself was the weak link, not the
 * network: `setAndAllowWhileIdle` is inexact, so Android defers it for minutes at
 * a time and throttles it to roughly one delivery per quarter hour in Doze, which
 * a 15-second interval cannot survive.
 *
 * Running the loop inside a service that stays alive removes both problems. Once
 * started from the foreground -- enrollment, the app being opened, boot -- the
 * service needs no further help from the system, and a service timer is not
 * subject to idle-alarm deferral. [START_STICKY] covers the remaining case, process
 * death: the platform restarts a sticky service on its own, without asking.
 */
class HeartbeatService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private val scheduleExecutor = Executors.newSingleThreadScheduledExecutor()

    @Volatile
    private var running = false
    private var wakeConnection: WakeConnection? = null
    private var networkMonitor: HeartbeatNetworkMonitor? = null


    /** Held for the life of the loop; see [acquireWakeLock]. */
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always within the five seconds the platform allows, before discovering
        // whether there is anything to do. Skipping it when un-enrolled would
        // instead leave the start pending and be killed.
        startInForeground()
        acquireWakeLock()

        if (!running) {
            running = true
            loopActive = true
            wakeConnection = WakeConnection(applicationContext).also { it.start() }
            networkMonitor = HeartbeatNetworkMonitor(applicationContext).also { it.start() }
            scheduleExecutor.scheduleWithFixedDelay({
                runCatching { com.fleet.dpc.feature.configuration.ProfileScheduleRuntime.tick(applicationContext) }
                    .onFailure { Log.w("FleetDpc", "Schedule evaluation unavailable (${it.javaClass.simpleName})") }
            }, 0, 1, java.util.concurrent.TimeUnit.SECONDS)
            executor.execute { loop() }
        }
        // Sticky, so the system brings the loop back after the process is killed.
        return START_STICKY
    }

    private fun loop() {
        try {
            var nextHttp = android.os.SystemClock.elapsedRealtime() + HeartbeatRecovery.initialMillis(Random.nextDouble())
            var nextLocal = android.os.SystemClock.elapsedRealtime()
            var retryAt = 0L
            var nextDrain = Long.MAX_VALUE
            var failures = 0
            var urgent = false
            var wasHealthy = false
            while (running && !Thread.currentThread().isInterrupted) {
                if (!Heartbeat.configured(this)) break

                var now = android.os.SystemClock.elapsedRealtime()
                if (WakeSignals.takeNetworkRecovery()) {
                    failures = 0
                    retryAt = now + HeartbeatRecovery.initialMillis(Random.nextDouble())
                    urgent = true
                }
                urgent = WakeSignals.take() || urgent
                val healthy = wakeConnection?.isHealthy() == true
                if (!wasHealthy && healthy) nextHttp = minOf(nextHttp, now + HeartbeatRecovery.initialMillis(Random.nextDouble()))
                if (wasHealthy && !healthy) nextHttp = minOf(nextHttp, now + Random.nextLong(1, 5_001))
                wasHealthy = healthy
                if (now >= nextLocal) {
                    urgent = runCatching { Heartbeat.localChanges(this) }.getOrDefault(false) || urgent
                    nextLocal = android.os.SystemClock.elapsedRealtime() + 5_000
                }
                now = android.os.SystemClock.elapsedRealtime()
                if (now < retryAt || (!urgent && now < minOf(nextHttp, nextDrain))) {
                    val networkDue = if (now < retryAt) retryAt else minOf(nextHttp, nextDrain)
                    WakeSignals.await((minOf(networkDue, nextLocal) - now).coerceAtLeast(1))
                    continue
                }
                urgent = false
                nextDrain = Long.MAX_VALUE

                val executed = try {
                    Heartbeat.runCycles(this)
                } catch (error: Throwable) {
                    // Command execution, the notification queue and the inventory
                    // builders all run inside a cycle and can throw something
                    // unexpected. Ending the loop over one bad cycle would leave a
                    // device that looks fine on the dashboard and silently receives
                    // nothing, with no error to explain it.
                    Log.e(TAG, "heartbeat cycle failed; continuing", error)
                    0
                }

                if (!running || !Heartbeat.configured(this)) break

                // Keep the watchdog fresh for as long as this loop is alive. It is
                // belt and braces -- the alarm receiver re-arms itself now -- but the
                // cost is one alarm, and losing reporting silently is a far worse
                // outcome than an extra one.
                runCatching { HeartbeatScheduler.start(this) }.onFailure {
                    Log.w(TAG, "reporting watchdog could not be armed (${it.javaClass.simpleName})")
                }

                // Immediate signals interrupt periodic waits, but never bypass
                // an outstanding failure backoff. Command drains stay fast.
                now = android.os.SystemClock.elapsedRealtime()
                if (!Heartbeat.lastAttemptSucceeded) {
                    retryAt = now + HeartbeatRecovery.retryMillis(failures++, Random.nextDouble())
                    nextDrain = retryAt
                } else {
                    failures = 0
                    retryAt = 0
                    nextHttp = if (healthy) WakeTiming.nextPeriodicMillis(nextHttp, now, Random.nextDouble())
                        else now + jitteredDelayMillis(minOf(5, DpcConfig.heartbeatIntervalSeconds(this)).toLong(), Random.nextDouble())
                    if (executed > 0) nextDrain = now + jitteredDelayMillis(DRAIN_AFTER_COMMAND_SECONDS, Random.nextDouble())
                }
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            running = false
            loopActive = false
            wakeConnection?.close()
            networkMonitor?.close()
            stopSelf()
        }
    }

    override fun onDestroy() {
        scheduleExecutor.shutdownNow()
        running = false
        loopActive = false
        wakeConnection?.close()
        networkMonitor?.close()
        executor.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the UI away must not be treated as unenrollment or stop reporting.
        if (DpcConfig.isEnrolled(this)) runCatching { HeartbeatScheduler.start(this, 30) }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * Keeps the CPU awake for as long as the reporting loop runs.
     *
     * The server asks a device to report every five seconds
     * ([DpcConfig.heartbeatIntervalSeconds]), and that cadence is what makes file
     * access work at any time: the file channel is opened and kept alive by the
     * reporting loop. `Thread.sleep` cannot deliver that cadence on its own -- a
     * suspended CPU is not woken by a sleep expiring -- so on an idle device the
     * loop degrades to roughly one report per wake-up, and the same suspension
     * starves the channel's keep-alive pings until a middlebox drops the socket.
     * That is the "file access needs the device open and the user active" symptom
     * this exists to remove.
     *
     * The lock is deliberately costed in. An enrolled device is managed equipment
     * whose job is to answer the server and serve its files, and it is released
     * the instant the loop stops -- un-enrolment, or the service being destroyed.
     */
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
        // Not reference counted: the guard above is the only acquire path, so a
        // single release always frees the lock.
        lock.setReferenceCounted(false)
        // No timeout on purpose. A timeout would have to be renewed from the very
        // loop the lock exists to keep running, so the first missed renewal would
        // be self-reinforcing.
        lock.acquire()
        wakeLock = lock
        Log.i(TAG, "wake lock acquired")
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) lock.release()
            Log.i(TAG, "wake lock released")
        }
        wakeLock = null
    }

    /**
     * Declares the type this service runs as.
     *
     * `dataSync` is the wrong type here and costs real reliability: Android 15 caps
     * a `dataSync` foreground service at six hours in any 24-hour window, and a 15s
     * heartbeat exhausts that in about 90 minutes of wall-clock time. The service
     * would then be killed, and because it could not be restarted from the
     * background it would stay dead until somebody opened the app -- the exact
     * symptom this rewrite exists to remove.
     *
     * `specialUse` has no such time cap and is the type Android provides for apps
     * whose work does not fit the other categories. A device owner managing a
     * device is that case; the subtype is declared in the manifest.
     */
    private fun startInForeground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Fleet DPC",
            NotificationManager.IMPORTANCE_LOW,
        )
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Fleet DPC")
            .setContentText("Managing this device")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        @Volatile internal var loopActive = false
            private set
        private const val TAG = "FleetDpc"
        private const val CHANNEL_ID = "fleet_dpc"
        private const val NOTIFICATION_ID = 1

        /**
         * Wake-lock tag, as it appears in `dumpsys power`. Named so a stuck lock
         * can be traced back to this service instead of guessed at.
         */
        private const val WAKE_LOCK_TAG = "FleetDpc:reporting"

        /** Kept so callers that predate [Heartbeat] keep compiling. */
        const val ACTION_UNENROLLED = Heartbeat.ACTION_UNENROLLED

        /** Kept so callers that predate [Heartbeat] keep compiling. */
        const val EXTRA_HTTP_CODE = Heartbeat.EXTRA_HTTP_CODE

        /** Seconds to wait before reporting again after a cycle executed commands. */
        private const val DRAIN_AFTER_COMMAND_SECONDS = 2L
    }
}

/**
 * The next wait before reporting again, spread so a fleet does not report in
 * unison.
 *
 * Every enrolled device is armed with the same interval, and a batch
 * configuration update is what makes that visible: hundreds of devices apply the
 * update on their own heartbeats, then all wait the same two seconds, and all
 * arrive at the newly configured server together. The server survives the
 * requests; what it cannot do is tell a synchronised fleet from a synchronised
 * fault, and the burst is the device-side half of a reconnect storm.
 *
 * The spread is only ever added, never subtracted. An interval is a promise about
 * how often a device reports, and reporting *sooner* than asked is what turns a
 * fleet into a flood. A fifth longer is well inside what the server already
 * tolerates -- it calls a device silent only after six missed cycles, with a five
 * minute floor -- and it is enough to break a lockstep.
 *
 * @param baseSeconds the interval the device would otherwise use.
 * @param jitter sampled per wait from `0.0..1.0`. Injected rather than drawn
 *   inside so the bounds can be asserted, which a random number does not allow.
 */
internal fun jitteredDelayMillis(baseSeconds: Long, jitter: Double): Long {
    if (baseSeconds <= 0L) return 0L
    val base = baseSeconds * 1000L
    val spread = maxOf((base * MAX_HEARTBEAT_JITTER).toLong(), MIN_JITTER_MILLIS)
    return base + (spread * jitter.coerceIn(0.0, 1.0)).toLong()
}

/** Largest fraction of a wait that may be added to break synchronisation. */
internal const val MAX_HEARTBEAT_JITTER = 0.2

/**
 * Floor on the spread, in milliseconds.
 *
 * A fifth of the two-second post-command drain is 400ms, which is not enough to
 * separate a large fleet from itself. The floor is applied to the spread before
 * the jitter fraction, so short waits get a usable spread without inflating a
 * long wait's.
 */
private const val MIN_JITTER_MILLIS = 1_000L
