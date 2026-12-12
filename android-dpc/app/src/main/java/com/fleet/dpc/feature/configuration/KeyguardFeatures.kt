package com.fleet.dpc.feature.configuration

import org.json.JSONArray

/** Public Android 14 DPM flags, not arbitrary int32 values or coercible strings. */
internal object KeyguardFeatures {
    private const val KNOWN_BITS = 0x3ff
    private val names = mapOf(
        "KEYGUARD_DISABLED_FEATURE_UNSPECIFIED" to 0,
        "CAMERA" to 2, "NOTIFICATIONS" to 4, "UNREDACTED_NOTIFICATIONS" to 8,
        "TRUST_AGENTS" to 16, "DISABLE_FINGERPRINT" to 32, "DISABLE_REMOTE_INPUT" to 64,
        "FACE" to 128, "IRIS" to 256, "BIOMETRICS" to 416,
        "SHORTCUTS" to 512, "ALL_FEATURES" to Int.MAX_VALUE,
    )

    fun parse(value: Any?): Int {
        if (value is JSONArray) {
            var mask = 0
            for (i in 0 until value.length()) {
                val name = value.get(i)
                require(name is String && name in names) { "keyguardDisabledFeatures contains an unsupported feature name" }
                mask = mask or names.getValue(name)
            }
            return mask
        }
        require(value is Int || value is Long) { "keyguardDisabledFeatures must be an integer bitmask or an array of supported feature names" }
        val mask = (value as Number).toLong()
        require(mask in 0..Int.MAX_VALUE.toLong() && (mask == Int.MAX_VALUE.toLong() || (mask and KNOWN_BITS.toLong().inv()) == 0L)) {
            "keyguardDisabledFeatures contains out-of-range or unsupported bits (allowed: 0..1023 or 2147483647)"
        }
        return mask.toInt()
    }
}
