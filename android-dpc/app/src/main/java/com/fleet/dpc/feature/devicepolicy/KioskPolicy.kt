package com.fleet.dpc.feature.devicepolicy

import org.json.JSONArray
import org.json.JSONObject

/** The command and configuration profile use one policy, not competing allowlists. */
internal data class KioskPolicy(val packages: List<String>, val launcher: String, val features: Int) {
    val mode get() = if (packages.size == 1) "single" else "multi"
    fun json() = JSONObject().put("packages", JSONArray(packages)).put("launcher", launcher).put("features", features)

    companion object {
        val featureBits = linkedMapOf("system_info" to 1, "notifications" to 2, "home" to 4,
            "overview" to 8, "global_actions" to 16, "keyguard" to 32)
        private val name = Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+")
        fun parse(o: JSONObject): KioskPolicy? {
            val mode = o.getString("mode")
            require(mode in setOf("none", "allowlist", "single", "multi")) { "unsupported kiosk mode (blocklist is not Lock Task)" }
            if (mode == "none") return null
            val packages = if (mode == "multi") {
                val a = o.getJSONArray("package_names")
                (0 until a.length()).map { a.getString(it) }
            } else listOf(o.getString("package_name"))
            require(packages.size in 1..32 && packages.distinct().size == packages.size && packages.all { it.length <= 255 && name.matches(it) }) {
                "kiosk requires 1–32 unique valid package names"
            }
            require(mode != "multi" || packages.size >= 2) { "multi-app kiosk requires at least two packages" }
            val launcher = if (mode == "multi") o.getString("launcher_package") else packages.single()
            require(launcher in packages) { "launcher must be an approved package" }
            var features = 0
            require(!o.has("features") || o.opt("features") is JSONObject) { "features must be an object" }
            o.optJSONObject("features")?.let { f ->
                for (key in f.keys()) {
                    require(key in featureBits && f.get(key) is Boolean) { "invalid Lock Task feature: $key" }
                    if (f.getBoolean(key)) features = features or featureBits.getValue(key)
                }
            }
            require(features and (2 or 8) == 0 || features and 4 != 0) { "Overview and Notifications require Home" }
            require(mode != "multi" || features and 4 != 0) { "multi-app navigation requires Home" }
            return KioskPolicy(packages, launcher, features)
        }
        fun fromJournal(o: JSONObject) = KioskPolicy(
            (0 until o.getJSONArray("packages").length()).map { o.getJSONArray("packages").getString(it) },
            o.getString("launcher"), o.getInt("features"))
        fun profile(o: JSONObject): JSONObject {
            require(o.keys().asSequence().all { it in setOf("mode", "packageName", "packageNames", "launcherPackage", "features") }) { "unexpected kiosk profile field" }
            val out = JSONObject().put("mode", o.getString("mode"))
            if (o.has("packageName")) out.put("package_name", o.get("packageName"))
            if (o.has("packageNames")) out.put("package_names", o.get("packageNames"))
            if (o.has("launcherPackage")) out.put("launcher_package", o.get("launcherPackage"))
            if (o.has("features")) out.put("features", o.get("features"))
            require(o.optString("mode") != "none" || o.length() == 1) { "none accepts only mode" }
            if (o.optString("mode") == "multi") require(!o.has("packageName")) { "multi-app cannot contain packageName" }
            else require(!o.has("packageNames") && !o.has("launcherPackage")) { "single-app cannot contain packageNames/launcherPackage" }
            parse(out)
            return out
        }
    }
}
