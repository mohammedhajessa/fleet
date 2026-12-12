package com.fleet.dpc.feature.monitoring

import com.fleet.dpc.feature.monitoring.HeartbeatStatusPolicy
import com.fleet.dpc.feature.monitoring.ReportingStatus

/**
 * Whether this device can still be believed to be enrolled.
 *
 * The DPC used to learn it had been un-enrolled only when the server rejected a
 * heartbeat. That is backwards: it cannot hear the server, so it never finds out.
 * The symptom was an app that showed "connected" to a device Fleet had deleted,
 * with no enrollment form and no way to get one back, while every command the
 * administrator sent sat in the queue undelivered.
 *
 * Silence is therefore reported, as a weaker signal than a rejection. What it must
 * not do is end the enrollment on its own. Android gives no promise that a
 * background heartbeat arrives on schedule -- idle alarms are deferred, the app is
 * frozen once it has been backgrounded for a while, and a tunnel can blip -- so a
 * device that is merely late would otherwise be declared un-enrolled repeatedly,
 * and the only offered remedy is re-enrolling, which creates a second host and
 * abandons the first. Fleet saying "I do not know this device" is evidence;
 * Fleet not having spoken for a few minutes is only an absence of evidence.
 */
enum class HeartbeatLink {
    /** Reporting recently. The stored enrollment can be trusted. */
    FRESH,

    /** Was enrolled, but has not been heard from for too long. */
    SILENT,

    /** Marked enrolled, but has never completed a heartbeat. */
    NEVER_REPORTED,
}

/**
 * Decides how much to trust the stored enrollment state.
 *
 * [intervalSeconds] is the heartbeat interval the device is using, so the
 * tolerance scales with it instead of assuming 15s: a device configured for a
 * longer interval should not be declared silent on the first missed beat.
 *
 * The multiplier is deliberately generous. One dropped cycle is routine -- the
 * network does this, and Android defers idle alarms -- and declaring a healthy
 * device un-enrolled would drop a working device's commands for a few seconds
 * every few minutes. What matters is catching a device that has been gone long
 * enough that the administrator is already wondering why nothing happens.
 *
 * @param nowEpochMs wall-clock now, in epoch milliseconds.
 * @param lastSuccessEpochMs when the last heartbeat succeeded, or 0 for never.
 */
fun heartbeatLink(
    nowEpochMs: Long,
    lastSuccessEpochMs: Long,
    intervalSeconds: Int,
): HeartbeatLink = when (HeartbeatStatusPolicy.evaluate(nowEpochMs, lastSuccessEpochMs, intervalSeconds)) {
    ReportingStatus.FRESH -> HeartbeatLink.FRESH
    ReportingStatus.SILENT -> HeartbeatLink.SILENT
    ReportingStatus.NEVER_REPORTED -> HeartbeatLink.NEVER_REPORTED
}
