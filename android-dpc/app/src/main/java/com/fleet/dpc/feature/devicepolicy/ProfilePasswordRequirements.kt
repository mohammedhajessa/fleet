package com.fleet.dpc.feature.devicepolicy

import android.app.admin.DevicePolicyManager as Dpm
import org.json.JSONObject

/** Owner-scoped password policy operations, independent of credential-reset commands. */
internal interface ProfilePasswordPlatform {
    fun quality(): Int
    fun setQuality(value: Int)
    fun read(field: String): Int
    fun write(field: String, value: Int)
}

/**
 * Android's minimum setters require an active quality even when setting zero.
 * Lowering quality disables subordinate requirements (and on Android R+ resets
 * their raw values to platform defaults, some of which are ONE, not zero).
 * Verify the effective requirement, not an impossible inactive raw-zero state.
 */
internal object ProfilePasswordRequirements {
    private val qualities = mapOf(
        "PASSWORD_QUALITY_UNSPECIFIED" to Dpm.PASSWORD_QUALITY_UNSPECIFIED,
        "PASSWORD_QUALITY_SOMETHING" to Dpm.PASSWORD_QUALITY_SOMETHING,
        "PASSWORD_QUALITY_NUMERIC" to Dpm.PASSWORD_QUALITY_NUMERIC,
        "PASSWORD_QUALITY_NUMERIC_COMPLEX" to Dpm.PASSWORD_QUALITY_NUMERIC_COMPLEX,
        "PASSWORD_QUALITY_ALPHABETIC" to Dpm.PASSWORD_QUALITY_ALPHABETIC,
        "PASSWORD_QUALITY_ALPHANUMERIC" to Dpm.PASSWORD_QUALITY_ALPHANUMERIC,
        "PASSWORD_QUALITY_COMPLEX" to Dpm.PASSWORD_QUALITY_COMPLEX,
    )
    private val minimumQualities = linkedMapOf(
        "passwordMinimumLength" to Dpm.PASSWORD_QUALITY_NUMERIC,
        "passwordMinimumLetters" to Dpm.PASSWORD_QUALITY_COMPLEX,
        "passwordMinimumUpperCase" to Dpm.PASSWORD_QUALITY_COMPLEX,
        "passwordMinimumLowerCase" to Dpm.PASSWORD_QUALITY_COMPLEX,
        "passwordMinimumNumeric" to Dpm.PASSWORD_QUALITY_COMPLEX,
        "passwordMinimumSymbols" to Dpm.PASSWORD_QUALITY_COMPLEX,
        "passwordMinimumNonLetter" to Dpm.PASSWORD_QUALITY_COMPLEX,
        "passwordHistoryLength" to Dpm.PASSWORD_QUALITY_UNSPECIFIED,
    )

    private fun requestedQuality(req: JSONObject): Int? {
        if (!req.has("passwordQuality")) return null
        val name = req.get("passwordQuality")
        require(name is String && name in qualities) { "unsupported passwordQuality" }
        return qualities.getValue(name)
    }

    private fun minimums(req: JSONObject): Map<String, Int> {
        require(req.keys().asSequence().all { it == "passwordQuality" || it in minimumQualities }) {
            "unsupported passwordRequirements field"
        }
        return minimumQualities.keys.filter { req.has(it) }.associateWith { field ->
            val value = req.get(field)
            require(value is Number && value.toLong() in 0..1000 && value.toDouble() == value.toLong().toDouble()) {
                "$field must be a nonnegative integer (at most 1000)"
            }
            value.toInt()
        }
    }

    fun apply(req: JSONObject, platform: ProfilePasswordPlatform) {
        val requestedQuality = requestedQuality(req)
        val minimums = minimums(req)
        val desiredQuality = requestedQuality ?: platform.quality()
        // Validate every positive constraint before changing any platform state.
        for ((field, value) in minimums) require(value == 0 || desiredQuality >= minimumQualities.getValue(field)) {
            "$field=$value requires password quality at least ${minimumQualities.getValue(field)}; requested/current quality is $desiredQuality"
        }
        // No temporary quality elevation or passcode reset. A real downgrade is
        // the requested policy/removal, not a workaround that must be rolled back.
        if (requestedQuality != null) platform.setQuality(requestedQuality)
        val actualQuality = platform.quality()
        check(actualQuality == desiredQuality) { "password quality setter/read-back mismatch" }
        for ((field, value) in minimums) {
            if (value == 0 && actualQuality < minimumQualities.getValue(field)) continue
            platform.write(field, value)
        }
    }

    fun matches(req: JSONObject, platform: ProfilePasswordPlatform): Boolean {
        val expectedQuality = requestedQuality(req)
        val minimums = minimums(req)
        val actualQuality = platform.quality()
        if (expectedQuality != null && actualQuality != expectedQuality) return false
        return minimums.all { (field, expected) ->
            if (actualQuality < minimumQualities.getValue(field)) expected == 0
            else platform.read(field) == expected
        }
    }
}
