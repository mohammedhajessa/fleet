package com.fleet.dpc.feature.monitoring

/** A reporting-status decision; silence is not evidence that enrollment ended. */
internal enum class ReportingStatus {
    FRESH,
    SILENT,
    NEVER_REPORTED,
}

/** Pure status policy. Android entry points and persistence stay outside this feature. */
internal object HeartbeatStatusPolicy {
    // Six missed beats, with a five-minute floor: Android may defer reporting
    // while idle, so a short gap must never be mistaken for lost enrollment.
    private const val MISSED_CYCLES_BEFORE_SILENT = 6L
    private const val MIN_SILENCE_TOLERANCE_MS = 300_000L

    fun evaluate(nowEpochMs: Long, lastSuccessEpochMs: Long, intervalSeconds: Int): ReportingStatus {
        if (lastSuccessEpochMs <= 0L) return ReportingStatus.NEVER_REPORTED

        val intervalMs = intervalSeconds.coerceAtLeast(1) * 1000L
        val toleranceMs = maxOf(intervalMs * MISSED_CYCLES_BEFORE_SILENT, MIN_SILENCE_TOLERANCE_MS)

        // An NTP correction or manual clock change must not look like a lost connection.
        val silenceMs = nowEpochMs - lastSuccessEpochMs
        if (silenceMs < 0) return ReportingStatus.FRESH

        return if (silenceMs > toleranceMs) ReportingStatus.SILENT else ReportingStatus.FRESH
    }
}
