package com.fleet.dpc.feature.remotecontrol

import java.util.concurrent.atomic.AtomicReference

/**
 * Adaptive frame-rate and quality controller for Android DPC remote control.
 *
 * Pure Kotlin (zero Android framework types) so every congestion, recovery,
 * deadline-pacing, and OS-floor rule is unit-testable on the JVM.
 *
 * Design goals:
 *  - Maximize smooth FPS up to the device's true Accessibility screenshot floor
 *    (~3 FPS / 340 ms on Android 12-16) without hitting the old 2x doubling cliff.
 *  - Protect control/click responsiveness on slow or congested internet by
 *    gating frame writes on OkHttp's `queuedBytes()` (never building up stale
 *    video frames ahead of clicks, pings, and acks).
 *  - Step resolution/quality/cadence down smoothly under congestion (AIMD) and
 *    recover gradually once the link stays clear, avoiding oscillation.
 */
class AdaptiveStreamController(
    initialMode: String = MODE_AUTO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val MODE_AUTO = "auto"
        const val MODE_LOW = "low"
        const val MODE_BALANCED = "balanced"
        const val MODE_HIGH = "high"

        const val NET_GOOD = "good"
        const val NET_ADAPTING = "adapting"
        const val NET_CONGESTED = "congested"

        /**
         * Maximum unsent WebSocket queue depth allowed before skipping a new
         * video frame write. 64 KB is roughly one medium WebP frame — keeping
         * the socket queue below this guarantees clicks/acks/pongs stay snappy.
         */
        const val MAX_QUEUED_BYTES = 64L * 1024L

        /** Severe queue depth that immediately signals congestion. */
        const val SEVERE_QUEUED_BYTES = 128L * 1024L

        /** High RTT threshold (ms) that signals slow uplink/downlink. */
        const val HIGH_RTT_MS = 700L

        /** Healthy RTT threshold (ms) required before stepping quality back up. */
        const val GOOD_RTT_MS = 350L

        /** Minimum gap between downward tier steps to avoid burst collapse. */
        const val STEP_DOWN_COOLDOWN_MS = 2_500L

        /** Continuous healthy window required before stepping quality up one tier. */
        const val STEP_UP_STABLE_MS = 8_000L

        /** Window during which repeated backpressure skips trigger a step-down. */
        const val BACKPRESSURE_WINDOW_MS = 3_000L

        /** Consecutive backpressure skips within [BACKPRESSURE_WINDOW_MS] to step down. */
        const val BACKPRESSURE_SKIPS_TO_STEP_DOWN = 2

        /**
         * Stepped OS screenshot floor discovery ladder (ms).
         * Replaces harsh 2x doubling (250 -> 500 -> 1000) so devices with a
         * ~333 ms AOSP ceiling settle at 340 ms (~2.9 FPS) instead of 500 ms.
         */
        private val FLOOR_LADDER_MS = longArrayOf(250L, 340L, 420L, 550L, 750L, 1000L, 1500L, 2500L, 5000L)

        /**
         * Adaptive encoding tiers ordered from lightest (index 0) to crispest (index 3).
         */
        val TIERS: List<StreamSpec> = listOf(
            StreamSpec(index = 0, name = "low", longestEdge = 540, webpQuality = 38, minIntervalMs = 550L),
            StreamSpec(index = 1, name = "medium", longestEdge = 760, webpQuality = 54, minIntervalMs = 360L),
            StreamSpec(index = 2, name = "balanced", longestEdge = 1080, webpQuality = 68, minIntervalMs = 250L),
            StreamSpec(index = 3, name = "high", longestEdge = 1440, webpQuality = 82, minIntervalMs = 250L),
        )

        /** Computes remaining sleep duration using deadline pacing (never adds encode time on top). */
        fun computeSleepMs(targetIntervalMs: Long, elapsedMs: Long): Long {
            return (targetIntervalMs - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        }

        /** Next higher floor step when Android answers ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT. */
        fun nextPlatformFloorMs(currentFloorMs: Long): Long {
            for (step in FLOOR_LADDER_MS) {
                if (step > currentFloorMs) return step
            }
            return FLOOR_LADDER_MS.last()
        }

        /** One step lower on the floor ladder when probing after sustained clean captures. */
        fun previousPlatformFloorMs(currentFloorMs: Long): Long {
            var prev = FLOOR_LADDER_MS.first()
            for (step in FLOOR_LADDER_MS) {
                if (step >= currentFloorMs) return prev
                prev = step
            }
            return prev
        }

        fun normalizeMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            MODE_LOW -> MODE_LOW
            MODE_BALANCED -> MODE_BALANCED
            MODE_HIGH -> MODE_HIGH
            else -> MODE_AUTO
        }
    }

    data class StreamSpec(
        val index: Int,
        val name: String,
        val longestEdge: Int,
        val webpQuality: Int,
        val minIntervalMs: Long,
    )

    data class Snapshot(
        val mode: String,
        val adaptive: Boolean,
        val spec: StreamSpec,
        val networkState: String,
        val lastQueuedBytes: Long,
    )

    private val lock = Any()
    private var mode: String = MODE_AUTO
    private var adaptive: Boolean = true
    private var ceilingIndex: Int = 2
    private var floorIndex: Int = 0
    private var currentIndex: Int = 2

    private var backpressureCount: Int = 0
    private var backpressureWindowStartMs: Long = 0L
    private var lastStepDownMs: Long = 0L
    private var healthySinceMs: Long = 0L
    private var lastRttMs: Long = 0L
    private var lastQueuedBytes: Long = 0L
    private var networkState: String = NET_GOOD

    private val published = AtomicReference<Snapshot>()

    init {
        setMode(initialMode)
    }

    /** Current lock-free snapshot read by the capture loop and metrics reporter. */
    fun snapshot(): Snapshot = published.get()

    /** True when the WebSocket send buffer has headroom for another video frame. */
    fun canSendFrame(queuedBytes: Long): Boolean {
        synchronized(lock) {
            lastQueuedBytes = queuedBytes.coerceAtLeast(0L)
            publishLocked()
        }
        return queuedBytes <= MAX_QUEUED_BYTES
    }

    /**
     * Switches operating mode live (at start or mid-session via `{"type":"quality"}`).
     *
     * - `auto`: starts at balanced (1080px / q68) and adapts freely down to low (540px / q38).
     * - `high`: targets 1440px / q82, still stepping down if the uplink stalls severely.
     * - `balanced`: targets 1080px / q68, stepping down only under real congestion.
     * - `low`: holds low bandwidth (540px / q38, ~550 ms) for constrained mobile links.
     */
    fun setMode(modeName: String) {
        val normalized = normalizeMode(modeName)
        val now = clockMs()
        synchronized(lock) {
            mode = normalized
            when (normalized) {
                MODE_LOW -> {
                    adaptive = false
                    ceilingIndex = 0
                    floorIndex = 0
                    currentIndex = 0
                }
                MODE_BALANCED -> {
                    adaptive = true
                    ceilingIndex = 2
                    floorIndex = 0
                    currentIndex = 2
                }
                MODE_HIGH -> {
                    adaptive = true
                    ceilingIndex = 3
                    floorIndex = 1
                    currentIndex = 3
                }
                else -> { // MODE_AUTO
                    adaptive = true
                    ceilingIndex = 2
                    floorIndex = 0
                    currentIndex = 2
                }
            }
            backpressureCount = 0
            backpressureWindowStartMs = 0L
            lastStepDownMs = 0L
            healthySinceMs = now
            networkState = NET_GOOD
            publishLocked()
        }
    }

    /** Records a frame skipped by [FramePump] because the WebSocket queue was full. */
    fun onBackpressured(queuedBytes: Long) {
        val now = clockMs()
        synchronized(lock) {
            lastQueuedBytes = queuedBytes.coerceAtLeast(0L)
            healthySinceMs = 0L
            if (backpressureWindowStartMs == 0L || now - backpressureWindowStartMs > BACKPRESSURE_WINDOW_MS) {
                backpressureWindowStartMs = now
                backpressureCount = 1
            } else {
                backpressureCount++
            }
            val severe = lastQueuedBytes >= SEVERE_QUEUED_BYTES
            if (adaptive && (severe || backpressureCount >= BACKPRESSURE_SKIPS_TO_STEP_DOWN)) {
                maybeStepDownLocked(now)
            } else {
                networkState = if (currentIndex <= floorIndex && lastQueuedBytes > MAX_QUEUED_BYTES) {
                    NET_CONGESTED
                } else {
                    NET_ADAPTING
                }
            }
            publishLocked()
        }
    }

    /** Records a successful frame write onto the WebSocket. */
    fun onFrameSent(queuedBytes: Long) {
        val now = clockMs()
        synchronized(lock) {
            lastQueuedBytes = queuedBytes.coerceAtLeast(0L)
            evaluateHealthLocked(now)
            publishLocked()
        }
    }

    /** Feeds latest measured round-trip latency (ms) from ping/pong telemetry. */
    fun onRttSample(rttMs: Long) {
        if (rttMs <= 0L) return
        val now = clockMs()
        synchronized(lock) {
            lastRttMs = rttMs
            if (adaptive && rttMs >= HIGH_RTT_MS) {
                healthySinceMs = 0L
                maybeStepDownLocked(now)
            } else {
                evaluateHealthLocked(now)
            }
            publishLocked()
        }
    }

    /** Periodic 1 Hz tick so quality recovers smoothly even on a static screen. */
    fun tick(queuedBytes: Long) {
        val now = clockMs()
        synchronized(lock) {
            lastQueuedBytes = queuedBytes.coerceAtLeast(0L)
            if (lastQueuedBytes > MAX_QUEUED_BYTES) {
                healthySinceMs = 0L
                if (adaptive && lastQueuedBytes >= SEVERE_QUEUED_BYTES) {
                    maybeStepDownLocked(now)
                } else {
                    networkState = if (currentIndex <= floorIndex) NET_CONGESTED else NET_ADAPTING
                }
            } else {
                evaluateHealthLocked(now)
            }
            publishLocked()
        }
    }

    private fun maybeStepDownLocked(now: Long) {
        if (currentIndex > floorIndex && (lastStepDownMs == 0L || now - lastStepDownMs >= STEP_DOWN_COOLDOWN_MS)) {
            currentIndex--
            lastStepDownMs = now
            backpressureCount = 0
            backpressureWindowStartMs = 0L
        }
        networkState = if (currentIndex <= floorIndex && (lastQueuedBytes > MAX_QUEUED_BYTES || lastRttMs >= HIGH_RTT_MS)) {
            NET_CONGESTED
        } else if (currentIndex < ceilingIndex) {
            NET_ADAPTING
        } else {
            NET_ADAPTING
        }
    }

    private fun evaluateHealthLocked(now: Long) {
        val rttHealthy = lastRttMs == 0L || lastRttMs <= GOOD_RTT_MS
        val queueHealthy = lastQueuedBytes == 0L
        if (queueHealthy && rttHealthy) {
            if (healthySinceMs == 0L) {
                healthySinceMs = now
            }
            if (adaptive && currentIndex < ceilingIndex && now - healthySinceMs >= STEP_UP_STABLE_MS) {
                currentIndex++
                healthySinceMs = now
            }
            networkState = if (currentIndex < ceilingIndex) NET_ADAPTING else NET_GOOD
        } else {
            healthySinceMs = 0L
            if (lastQueuedBytes > MAX_QUEUED_BYTES || lastRttMs >= HIGH_RTT_MS) {
                networkState = if (currentIndex <= floorIndex) NET_CONGESTED else NET_ADAPTING
            }
        }
    }

    private fun publishLocked() {
        published.set(
            Snapshot(
                mode = mode,
                adaptive = adaptive,
                spec = TIERS[currentIndex],
                networkState = networkState,
                lastQueuedBytes = lastQueuedBytes,
            )
        )
    }
}
