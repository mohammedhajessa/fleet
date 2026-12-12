package com.fleet.dpc.feature.devicepolicy

/** Temporary product pause. Keep ownership, authorized exit and journal recovery intact. */
internal object KioskAvailability {
    const val NEW_STARTS_ENABLED = false
    const val DISABLED_REASON = "New kiosk sessions are temporarily disabled; exit and recovery remain available for existing owned sessions"
}
