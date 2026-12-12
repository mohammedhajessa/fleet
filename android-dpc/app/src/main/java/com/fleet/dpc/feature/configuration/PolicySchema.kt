package com.fleet.dpc.feature.configuration

import java.math.BigDecimal
import org.json.JSONArray
import org.json.JSONObject

/** Supported subset of Fleet's Android JSON configuration profile for a custom Device Owner. */
internal object PolicySchema {
    private val bools = setOf("cameraDisabled", "screenCaptureDisabled", "dataRoamingDisabled",
        "smsDisabled", "wifiConfigDisabled", "bluetoothConfigDisabled", "statusBarDisabled",
        "bluetoothContactSharingDisabled", "usbFileTransferDisabled", "usbDataSignalingDisabled",
        "autoTimeRequired", "bluetoothDisabled", "setWallpaperDisabled", "funDisabled",
        "fleetDpcDebuggingDisabled", "factoryResetDisabled", "networkResetDisabled", "fleetDpcAppsControlDisabled")
    private val numbers = setOf("maximumTimeToLock", "passwordExpirationTimeout")
    private val passwordNumbers = setOf("passwordMinimumLength", "passwordMinimumLetters",
        "passwordMinimumUpperCase", "passwordMinimumLowerCase", "passwordMinimumNumeric",
        "passwordMinimumSymbols", "passwordMinimumNonLetter", "passwordHistoryLength")
    private val qualities = setOf("PASSWORD_QUALITY_UNSPECIFIED", "PASSWORD_QUALITY_SOMETHING",
        "PASSWORD_QUALITY_NUMERIC", "PASSWORD_QUALITY_NUMERIC_COMPLEX", "PASSWORD_QUALITY_ALPHABETIC",
        "PASSWORD_QUALITY_ALPHANUMERIC", "PASSWORD_QUALITY_COMPLEX")
    private val complexities = setOf("COMPLEXITY_NONE", "COMPLEXITY_LOW", "COMPLEXITY_MEDIUM", "COMPLEXITY_HIGH")
    private val policyNumbers = setOf("minimumPasswordLength", "maximumPasswordsForWipe",
        "passwordExpirationTimeout", "passwordHistoryLength")

    fun validate(profile: JSONObject?, apiLevel: Int = Int.MAX_VALUE) {
        if (profile == null) return // no applicable profiles: clear managed policy
        require(!(profile.has("passwordRequirements") && profile.has("passwordPolicies"))) {
            "passwordRequirements and passwordPolicies cannot both control the same screen lock"
        }
        for (key in profile.keys()) {
            val value = profile.get(key)
            when (key) {
                in BrowserAppPolicySchema.fields -> BrowserAppPolicySchema.validate(key, value)
                "keyguardDisabledFeatures" -> KeyguardFeatures.parse(value)
                in bools -> {
                    require(value is Boolean) { "$key must be boolean" }
                    if (key == "usbDataSignalingDisabled" && apiLevel < 31) {
                        throw UnsupportedOperationException("$key requires Android API 31 or later")
                    }
                    if (key == "bluetoothDisabled" && apiLevel < 26) {
                        throw UnsupportedOperationException("bluetoothDisabled requires Android API 26 or later")
                    }
                }
                in numbers -> when (key) {
                    "maximumTimeToLock" -> profile.put(key, parseMaximumTimeToLock(value))
                    else -> require(value is Number && value.toLong() >= 0 &&
                        value.toDouble() == value.toLong().toDouble()) {
                        "$key must be a nonnegative integer"
                    }
                }
                "passwordRequirements" -> {
                    require(value is JSONObject) { "$key must be an object" }
                    for (field in value.keys()) {
                        val v = value.get(field)
                        when (field) {
                            "passwordQuality" -> require(v is String && v in qualities) { "unsupported passwordQuality" }
                            in passwordNumbers -> require(v is Number && v.toLong() in 0..1000 && v.toDouble() == v.toLong().toDouble()) {
                                "$field must be a nonnegative integer (at most 1000)"
                            }
                            else -> error("unsupported passwordRequirements field: $field")
                        }
                    }
                }
                "passwordPolicies" -> {
                    require(value is JSONArray && value.length() == 1) { "$key requires one device-scoped entry" }
                    val policy = value.getJSONObject(0)
                    for (field in policy.keys()) when (val v = policy.get(field)) {
                        is String -> when (field) {
                            "passwordScope" -> require(v == "SCOPE_DEVICE") { "only SCOPE_DEVICE is supported" }
                            "passwordQuality" -> require(v in complexities) { "unsupported passwordPolicies quality" }
                            else -> error("unsupported passwordPolicies field: $field")
                        }
                        is Number -> require(field in policyNumbers && v.toLong() >= 0 && v.toDouble() == v.toLong().toDouble()) {
                            "unsupported or invalid passwordPolicies field: $field"
                        }
                        else -> error("unsupported passwordPolicies field: $field")
                    }
                }
                "fleetDpcApplications" -> {
                    require(value is JSONArray) { "$key must be an array" }
                    val seen = mutableSetOf<String>()
                    for (i in 0 until value.length()) {
                        val item = value.optJSONObject(i) ?: error("$key[$i] must be an object")
                        require(item.keys().asSequence().toSet() == setOf("packageName", "hidden")) {
                            "$key[$i] requires only packageName and hidden"
                        }
                        val pkg = item.get("packageName")
                        require(pkg is String && pkg.matches(Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+")) && seen.add(pkg)) {
                            "$key[$i] has invalid or repeated packageName"
                        }
                        require(item.get("hidden") is Boolean) { "$key[$i].hidden must be boolean" }
                    }
                }
                "fleetDpcKiosk" -> {
                    require(value is JSONObject) { "$key must be an object" }
                    com.fleet.dpc.feature.devicepolicy.KioskPolicy.profile(value)
                }
                else -> throw UnsupportedOperationException("unsupported Fleet DPC profile field: $key")
            }
        }
    }

    /** Keys removed by an edit are reset to their unmanaged baseline. */
    fun removedKeys(previous: JSONObject?, next: JSONObject?): Set<String> =
        previous?.keys()?.asSequence()?.filter { next?.has(it) != true }?.toSet() ?: emptySet()

    /**
     * Centralized, overflow-safe parser for maximumTimeToLock.
     *
     * Fleet's server-facing profile JSON may represent this value as a decimal
     * integer string, while Android DevicePolicyManager requires a nonnegative
     * Long in milliseconds. Numeric JSON values are also accepted for
     * compatibility with already-stored or older profiles.
     */
    fun parseMaximumTimeToLock(value: Any?): Long {
        val text = when (value) {
            is String -> value
            is Number -> value.toString()
            else -> throw IllegalArgumentException("maximumTimeToLock must be a nonnegative integer")
        }
        if (text.isEmpty() || !text.matches(Regex("[0-9]+"))) {
            throw IllegalArgumentException("maximumTimeToLock must be a nonnegative integer")
        }
        val decimal = try {
            BigDecimal(text)
        } catch (_: NumberFormatException) {
            throw IllegalArgumentException("maximumTimeToLock must be a nonnegative integer")
        }
        if (decimal.compareTo(BigDecimal.ZERO) < 0 ||
            decimal.compareTo(BigDecimal(Long.MAX_VALUE.toString())) > 0) {
            throw IllegalArgumentException("maximumTimeToLock must be a nonnegative integer")
        }
        return try {
            decimal.longValueExact()
        } catch (_: ArithmeticException) {
            throw IllegalArgumentException("maximumTimeToLock must be a nonnegative integer")
        }
    }

    // Compatibility aliases for callers and tests that name the same parser.
    fun parseMilliseconds(value: Any?): Long = parseMaximumTimeToLock(value)
    fun parseTimeToLock(value: Any?): Long = parseMaximumTimeToLock(value)

    /** Returns a copy with server-facing string values normalized to DPM values. */
    fun normalize(profile: JSONObject?): JSONObject? {
        if (profile == null) return null
        val copy = JSONObject(profile.toString())
        if (copy.has("maximumTimeToLock")) {
            copy.put("maximumTimeToLock", parseMaximumTimeToLock(copy.get("maximumTimeToLock")))
        }
        // Preserve historical keyguard input here: this method also loads old
        // attempted state for removal. A legacy unknown bit must not prevent
        // resetting it to zero. Fresh values are strictly parsed at validation,
        // setter and getter boundaries instead.
        return copy
    }

    /** Includes partial attempts until the entire replacement (including resets) verifies. */
    fun managedState(previous: JSONObject?, next: JSONObject): JSONObject = JSONObject().apply {
        previous?.keys()?.forEach { key ->
            put(key, if (key == "maximumTimeToLock") parseMaximumTimeToLock(previous.get(key)) else previous.get(key))
        }
        next.keys().forEach { key ->
            put(key, if (key == "maximumTimeToLock") parseMaximumTimeToLock(next.get(key)) else next.get(key))
        }
        val apps = linkedMapOf<String, JSONObject>()
        for (profile in listOf(previous, next)) profile?.optJSONArray("fleetDpcApplications")?.let { entries ->
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                apps[entry.getString("packageName")] = entry
            }
        }
        if (apps.isNotEmpty()) put("fleetDpcApplications", JSONArray(apps.values.toList()))
    }

    /** Keep restored fields observable while browser attestation is pending. */
    fun readBackState(previous: JSONObject?, next: JSONObject?): JSONObject = JSONObject(next?.toString() ?: "{}").apply {
        previous?.let {
            val reset = resetValues(it)
            for (key in removedKeys(previous,next)) put(key,reset.get(key))
        }
    }

    fun resetValues(old: JSONObject): JSONObject = JSONObject().apply {
        for (key in old.keys()) when (key) {
            in BrowserAppPolicySchema.fields -> put(key, JSONObject())
            "maximumTimeToLock", "keyguardDisabledFeatures", "passwordExpirationTimeout" -> put(key, 0)
            "passwordRequirements" -> put(key, JSONObject().apply {
                for (field in old.getJSONObject(key).keys())
                    put(field, if (field == "passwordQuality") "PASSWORD_QUALITY_UNSPECIFIED" else 0)
            })
            "passwordPolicies" -> put(key, JSONArray().put(JSONObject().apply {
                for (field in old.getJSONArray(key).getJSONObject(0).keys()) put(field, when (field) {
                    "passwordScope" -> "SCOPE_DEVICE"
                    "passwordQuality" -> "COMPLEXITY_NONE"
                    else -> 0
                })
            }))
            "fleetDpcApplications" -> put(key, JSONArray().apply {
                val apps = old.getJSONArray(key)
                for (i in 0 until apps.length()) put(JSONObject().put("packageName",
                    apps.getJSONObject(i).getString("packageName")).put("hidden", false))
            })
            "fleetDpcKiosk" -> put(key, JSONObject().put("mode", "none"))
            else -> put(key, false)
        }
    }

    fun removedApplications(previous: JSONObject?, next: JSONObject?): JSONArray {
        val removed = JSONArray()
        val prior = previous?.optJSONArray("fleetDpcApplications") ?: return removed
        val after = next?.optJSONArray("fleetDpcApplications") ?: return removed // whole field reset separately
        val wanted = (0 until after.length()).map { after.getJSONObject(it).getString("packageName") }.toSet()
        for (i in 0 until prior.length()) {
            val name = prior.getJSONObject(i).getString("packageName")
            if (name !in wanted) removed.put(JSONObject().put("packageName", name).put("hidden", false))
        }
        return removed
    }
}
