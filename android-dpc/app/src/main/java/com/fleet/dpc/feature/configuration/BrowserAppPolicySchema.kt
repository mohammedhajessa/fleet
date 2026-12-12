package com.fleet.dpc.feature.configuration

import org.json.JSONArray
import org.json.JSONObject

/** The two custom profile extensions; no AMAPI/application-install transport changes. */
internal object BrowserAppPolicySchema {
    val fields = setOf("fleetDpcBrowserPolicy", "fleetDpcAppInstallationPolicy")
    private val packagePattern = Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+")
    // Deliberately narrower than Chrome's pattern language: domains, http(s) URLs,
    // optional . exact-host marker and prefix paths. Bare hosts include subdomains.
    // No credentials, ports, queries, wildcard subdomains or wildcard paths.
    private val urlPattern = Regex("(https?://)?\\.?[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*(?:/(?:[A-Za-z0-9_./~-]|%[0-9A-Fa-f]{2})*)?")

    fun keys(o: JSONObject, allowed: Set<String>, path: String) {
        require(o.keys().asSequence().all { it in allowed }) { "$path has an unknown field" }
    }
    fun packages(o: JSONObject, key: String): List<String> = strings(o, key).onEach {
        require(packagePattern.matches(it)) { "$key requires Android package names" }
    }
    fun strings(o: JSONObject, key: String): List<String> {
        if (!o.has(key)) return emptyList()
        val array = o.get(key)
        require(array is JSONArray && array.length() <= 500) { "$key must be an array (at most 500 entries)" }
        val list = (0 until array.length()).map {
            val v = array.get(it)
            require(v is String && v.isNotEmpty() && v.length <= 2048) { "$key requires nonempty strings" }
            v
        }
        require(list.distinct().size == list.size) { "$key contains duplicates" }
        return list
    }
    private fun bool(o: JSONObject, key: String) {
        require(!o.has(key) || o.get(key) is Boolean) { "$key must be boolean" }
    }
    private fun enum(o: JSONObject, key: String, values: Set<String>) {
        require(!o.has(key) || o.get(key) in values) { "$key has an unsupported value" }
    }
    fun entries(o: JSONObject, key: String): List<JSONObject> {
        if (!o.has(key)) return emptyList()
        val a = o.get(key)
        require(a is JSONArray && a.length() <= 500) { "$key must be an array (at most 500 entries)" }
        return (0 until a.length()).map { a.getJSONObject(it) }
    }
    fun validate(field: String, value: Any) {
        require(value is JSONObject) { "$field must be an object" }
        if (field == "fleetDpcBrowserPolicy") browser(value) else installation(value)
        validatePackageClaims(JSONObject().put(field,value))
    }
    private fun browser(o: JSONObject) {
        keys(o, setOf("allowedBrowsers", "blockedBrowsers", "blockMethod", "managedBrowser", "defaultBrowser"), "browser policy")
        val allowed = packages(o, "allowedBrowsers")
        val blocked = packages(o, "blockedBrowsers")
        require(allowed.intersect(blocked.toSet()).isEmpty()) { "a browser cannot be both allowed and blocked" }
        enum(o, "blockMethod", setOf("hide", "suspend"))
        if (o.has("defaultBrowser")) packages(JSONObject().put("defaultBrowser", JSONArray().put(o.get("defaultBrowser"))), "defaultBrowser")
        if (!o.has("managedBrowser")) return
        val m = o.getJSONObject("managedBrowser")
        keys(m, setOf("packageName", "urlAllowlist", "urlBlocklist", "incognitoDisabled", "downloads"), "managedBrowser")
        val pkg = m.getString("packageName")
        require(packagePattern.matches(pkg)) { "managedBrowser.packageName is invalid" }
        require(pkg !in blocked && (allowed.isEmpty() || pkg in allowed)) { "managed browser must remain accessible" }
        bool(m, "incognitoDisabled")
        for (key in listOf("urlAllowlist", "urlBlocklist")) for (pattern in strings(m, key)) {
            require(pattern == "*" || (urlPattern.matches(pattern) && !pattern.contains(".."))) { "$key contains an unsupported URL pattern" }
        }
        if (m.has("downloads")) {
            val d = m.getJSONObject("downloads")
            keys(d, setOf("mode", "extensions"), "downloads")
            require(d.has("mode")) { "downloads.mode is required" }
            enum(d, "mode", setOf("allow_all", "block_all", "block_apk", "block_extensions", "allow_extensions"))
            val extensions = strings(d, "extensions")
            require(extensions.all { it.matches(Regex("[a-z0-9]{1,16}")) }) { "extensions must be lowercase suffixes without dots" }
            require(if (d.getString("mode").endsWith("_extensions")) extensions.isNotEmpty() else !d.has("extensions")) { "extensions are required only for extension modes" }
        }
    }
    private fun installation(o: JSONObject) {
        keys(o, setOf("userInstallationMode", "managedInstallationsEnabled", "userUninstallDisabled", "packages", "blockedPackages", "allowedPackages", "allowlistMode", "permissions", "defaultPermissionPolicy"), "installation policy")
        enum(o, "userInstallationMode", setOf("allow", "block_unknown_sources", "block_unknown_sources_globally", "block_all"))
        bool(o, "managedInstallationsEnabled")
        bool(o, "userUninstallDisabled")
        require(o.optString("userInstallationMode") != "block_all" ||
            (o.has("managedInstallationsEnabled") && !o.getBoolean("managedInstallationsEnabled"))) {
            "block_all also blocks Fleet installs; set managedInstallationsEnabled=false explicitly"
        }
        val allowed = packages(o, "allowedPackages")
        packages(o, "blockedPackages")
        enum(o, "allowlistMode", setOf("visible_user_apps", "launchable_user_apps", "installable_packages"))
        require(allowed.isEmpty() || o.has("allowlistMode")) { "allowedPackages requires an explicit allowlistMode" }
        val seen = mutableSetOf<String>()
        for (p in entries(o, "packages")) {
            keys(p, setOf("packageName", "hidden", "suspended", "uninstallBlocked"), "packages")
            val pkg = p.getString("packageName")
            require(packagePattern.matches(pkg) && seen.add(pkg) && p.length() > 1) { "packages requires unique packageName and an operation" }
            for (key in listOf("hidden", "suspended", "uninstallBlocked")) bool(p, key)
        }
        enum(o, "defaultPermissionPolicy", setOf("prompt", "auto_grant", "auto_deny"))
        val permissions = mutableSetOf<String>()
        for (p in entries(o, "permissions")) {
            keys(p, setOf("packageName", "permission", "state"), "permissions")
            require(p.length() == 3 && packagePattern.matches(p.getString("packageName"))) { "permission entry requires packageName, permission and state" }
            require(p.getString("permission").matches(Regex("[A-Za-z_][A-Za-z_0-9.]+"))) { "invalid permission name" }
            enum(p, "state", setOf("grant", "deny", "default"))
            require(permissions.add(p.getString("packageName") + ":" + p.getString("permission"))) { "duplicate permission rule" }
        }
    }

    /** Reject ambiguous ownership instead of letting two top-level fields race. */
    fun validateCombined(profile: JSONObject) {
        val app = profile.optJSONObject("fleetDpcAppInstallationPolicy")
        validatePackageClaims(profile)
        if (fields.any { profile.has(it) }) {
            require(!profile.has("fleetDpcApplications")) { "legacy fleetDpcApplications cannot be combined with browser/app policy controls" }
        }
        val kiosk = profile.optJSONObject("fleetDpcKiosk")
        if (kiosk != null && kiosk.optString("mode") != "none") {
          val policy = com.fleet.dpc.feature.devicepolicy.KioskPolicy.parse(com.fleet.dpc.feature.devicepolicy.KioskPolicy.profile(kiosk))!!
          for (pkg in policy.packages) {
            profile.optJSONArray("fleetDpcApplications")?.let { legacy ->
                require((0 until legacy.length()).none { legacy.getJSONObject(it).optString("packageName") == pkg && legacy.getJSONObject(it).optBoolean("hidden") }) {
                    "kiosk package conflicts with legacy hidden application"
                }
            }
            profile.optJSONObject("fleetDpcBrowserPolicy")?.let { b ->
                val allowed = packages(b, "allowedBrowsers")
                val browser = pkg in setOf("com.brave.browser", "com.android.chrome") || pkg == b.optJSONObject("managedBrowser")?.optString("packageName")
                require(pkg !in packages(b, "blockedBrowsers") && (!browser || allowed.isEmpty() || pkg in allowed)) { "kiosk package conflicts with browser access rules" }
            }
            app?.let { a ->
                val allowed = packages(a, "allowedPackages")
                require(pkg !in packages(a, "blockedPackages") && (allowed.isEmpty() || pkg in allowed) &&
                    entries(a, "packages").none { it.getString("packageName") == pkg && (it.optBoolean("hidden") || it.optBoolean("suspended")) }) {
                    "kiosk package conflicts with application access rules"
                }
            }
          }
        }
    }

    /** Same-state claims coalesce; no last-writer precedence. Device discovery adds runtime checks. */
    fun validatePackageClaims(profile: JSONObject) {
        val claims = linkedMapOf<Pair<String,String>, Pair<Boolean,String>>()
        fun claim(pkg: String, kind: String, state: Boolean, source: String) {
            val key = pkg to kind
            val prior = claims[key]
            require(prior == null || prior.first == state) {
                "conflicting package policy for $pkg.$kind: ${prior?.second}=${prior?.first} vs $source=$state"
            }
            claims[key] = state to source
        }
        val browser = profile.optJSONObject("fleetDpcBrowserPolicy")
        val app = profile.optJSONObject("fleetDpcAppInstallationPolicy")
        val knownBrowsers = setOf("com.android.chrome", "com.brave.browser") +
            browser?.let { packages(it,"allowedBrowsers") + packages(it,"blockedBrowsers") + listOfNotNull(it.optJSONObject("managedBrowser")?.optString("packageName")) }.orEmpty()
        browser?.let { b ->
            val allowed = packages(b,"allowedBrowsers")
            val method = if (b.optString("blockMethod","suspend") == "hide") "hidden" else "suspended"
            for (pkg in packages(b,"blockedBrowsers") + if (allowed.isNotEmpty()) knownBrowsers.filter { it !in allowed } else emptyList())
                claim(pkg,method,true,"fleetDpcBrowserPolicy")
            for (pkg in allowed + listOfNotNull(b.optJSONObject("managedBrowser")?.optString("packageName"))) {
                claim(pkg,"hidden",false,"fleetDpcBrowserPolicy access")
                claim(pkg,"suspended",false,"fleetDpcBrowserPolicy access")
            }
        }
        app?.let { a ->
            val allowed = packages(a,"allowedPackages")
            val method = if (a.optString("allowlistMode") == "visible_user_apps") "hidden" else "suspended"
            for (pkg in allowed) claim(pkg,method,false,"fleetDpcAppInstallationPolicy allowlist")
            for (pkg in packages(a,"blockedPackages")) claim(pkg,"suspended",true,"fleetDpcAppInstallationPolicy blocklist")
            for (p in entries(a,"packages")) for (kind in listOf("hidden","suspended","uninstallBlocked")) if (p.has(kind))
                claim(p.getString("packageName"),kind,p.getBoolean(kind),"fleetDpcAppInstallationPolicy packages")
        }
    }
}
