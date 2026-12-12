package com.fleet.dpc.feature.enrollment

/**
 * Client-side validation for the administrator-facing Assignment-To value.
 *
 * Fleet is authoritative for global uniqueness, but rejecting an obviously
 * unusable value before provisioning avoids a device completing Android setup
 * and only then failing enrollment. The same 128-character/control-character
 * rules are enforced server-side.
 */
internal object EnrollmentAssignment {
    const val MAX_LENGTH = 128

    fun normalizeOrNull(raw: String?): String? {
        val value = raw?.trim() ?: return null
        if (value.isEmpty() || value.codePointCount(0, value.length) > MAX_LENGTH) {
            return null
        }
        if (value.any { it.isISOControl() }) return null
        return value
    }
}
