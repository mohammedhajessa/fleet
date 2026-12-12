package com.fleet.dpc.feature.devicepolicy

internal class KioskCommandTimingException(val code: String, message: String) : IllegalArgumentException(message)

/** Preserve the original five-minute lifetime and 30-second future guard; name
 * the failed condition instead of mislabelling clock skew as queue expiration. */
internal object KioskCommandTiming {
    fun validate(issued: Long, expires: Long, now: Long) {
        if (issued <= 0 || expires <= issued || expires - issued > 300_000) {
            throw KioskCommandTimingException("kiosk_invalid_deadline", "Invalid kiosk delivery deadline; command lifetime must be positive and at most five minutes")
        }
        if (issued > now + 120_000) {
            throw KioskCommandTimingException("kiosk_clock_skew", "Kiosk command is future-dated by ${issued - now} ms relative to the device clock (maximum 120000 ms). Check device/server automatic date and time. issued_at=$issued device_now=$now expires_at=$expires; no kiosk changes applied")
        }
        if (expires <= now) {
            throw KioskCommandTimingException("kiosk_command_expired", "Kiosk delivery deadline passed by ${now - expires} ms. issued_at=$issued device_now=$now expires_at=$expires; no kiosk changes applied")
        }
    }
}
