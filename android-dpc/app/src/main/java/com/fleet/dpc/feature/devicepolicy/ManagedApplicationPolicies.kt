package com.fleet.dpc.feature.devicepolicy

import com.fleet.dpc.feature.configuration.BrowserAppPolicySchema as Schema
import org.json.JSONArray
import org.json.JSONObject

internal data class PolicyPackage(val name: String, val system: Boolean, val browser: Boolean, val protected: Boolean,
    val protectionReasons: Set<String> = if (protected) setOf("protected_package") else emptySet())

/** Only package-policy operations, injectable for tests. The existing profile executor owns results/lifecycle. */
internal interface ApplicationPolicyPlatform {
    val apiLevel: Int
    val deviceOwner: Boolean
    fun packages(): List<PolicyPackage>
    fun read(control: JSONObject): Any
    fun write(control: JSONObject, value: Any)
    fun load(field: String): JSONArray
    /** Must be durable before any platform mutation. */
    fun save(field: String, controls: JSONArray)
    fun browserVersion(packageName: String): BrowserPackageVersion?
}

internal class ManagedApplicationPolicies(private val platform: ApplicationPolicyPlatform) {
    private fun same(a: Any, b: Any): Boolean = if (a is JSONObject && b is JSONObject) {
        a.keys().asSequence().toSet() == b.keys().asSequence().toSet() && a.keys().asSequence().all { same(a.get(it), b.get(it)) }
    } else if (a is JSONArray && b is JSONArray) {
        a.length() == b.length() && (0 until a.length()).all { same(a.get(it), b.get(it)) }
    } else a == b
    private fun id(c: JSONObject) = c.getString("kind") + ":" + c.getString("target") + ":" + c.optString("permission")
    private fun controls(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }

    private fun plan(field: String, policy: JSONObject, includeManagedBrowser: Boolean = true): List<JSONObject> {
        Schema.validate(field, policy)
        if (!platform.deviceOwner) throw UnsupportedOperationException("browser/application profiles require Device Owner")
        val result = mutableListOf<JSONObject>()
        val packages = platform.packages().associateBy { it.name }
        fun control(kind: String, target: String, value: Any, permission: String? = null) {
            result += JSONObject().put("kind", kind).put("target", target).put("desired", value).apply {
                if (permission != null) put("permission", permission)
            }
        }
        fun packageControl(kind: String, pkg: String, value: Any, permission: String? = null) {
            val info = packages[pkg] ?: throw UnsupportedOperationException("requested package is not installed: $pkg")
            require(!info.protected) { "package policy cannot target a protected management/system/recovery package: $pkg (${info.protectionReasons.joinToString()})" }
            control(kind, pkg, value, permission)
        }
        if (field == "fleetDpcBrowserPolicy") {
            if (policy.has("defaultBrowser")) throw UnsupportedOperationException(
                "defaultBrowser: RoleManager requires user/system authority; preferred VIEW activities do not prove the browser role")
            val allowed = Schema.packages(policy, "allowedBrowsers")
            val blocked = Schema.packages(policy, "blockedBrowsers")
            for (pkg in allowed + blocked) {
                val info = packages[pkg] ?: throw UnsupportedOperationException("browser package is not installed: $pkg")
                require(info.browser || controls(platform.load(field)).any { it.optString("target") == pkg }) { "requested package is not a detected HTTP(S) browser: $pkg" }
                require(!info.protected) { "browser policy cannot target a protected package: $pkg (${info.protectionReasons.joinToString()})" }
            }
            val method = if (policy.optString("blockMethod", "suspend") == "hide") "hidden" else "suspended"
            // Include previously discovered hidden browsers: intent resolution may omit them.
            val priorBrowsers = controls(platform.load(field)).filter { it.optString("kind") in setOf("hidden", "suspended") }.map { it.getString("target") }
            val browsers = packages.values.filter { it.browser }.map { it.name }.toSet() + priorBrowsers
            for (pkg in browsers.sorted()) {
                if (pkg in blocked || (allowed.isNotEmpty() && pkg !in allowed)) packageControl(method, pkg, true)
                else if (pkg in allowed) packageControl(method, pkg, false)
            }
            policy.optJSONObject("managedBrowser")?.takeIf { includeManagedBrowser }?.let { browser ->
                val pkg = browser.getString("packageName")
                val installed = platform.browserVersion(pkg).takeIf { packages.containsKey(pkg) }
                val version = ManagedBrowserCompatibility.chromiumMajor(pkg, installed)
                if (version < 86) throw UnsupportedOperationException(
                    "${ManagedBrowserCompatibility.description(pkg, installed)} uses Chromium $version; URLAllowlist/URLBlocklist requires Chromium 86+")
                val config = JSONObject()
                val allow = Schema.strings(browser, "urlAllowlist")
                val block = Schema.strings(browser, "urlBlocklist")
                if (allow.isNotEmpty()) {
                    config.put("URLAllowlist", JSONArray(allow))
                    config.put("URLBlocklist", JSONArray((block + "*").distinct()))
                } else if (browser.has("urlBlocklist")) config.put("URLBlocklist", JSONArray(block))
                if (browser.has("incognitoDisabled")) config.put("IncognitoModeAvailability", if (browser.getBoolean("incognitoDisabled")) 1 else 0)
                browser.optJSONObject("downloads")?.let { download ->
                    val mode = download.getString("mode")
                    if (mode !in setOf("allow_all", "block_all")) throw UnsupportedOperationException(
                        "This adapter has no reliable APK/file-extension download policy; install restrictions do not block downloads")
                    if (version < 131) throw UnsupportedOperationException("${ManagedBrowserCompatibility.description(pkg, installed)} uses Chromium $version; DownloadRestrictions on Android requires Chromium 131+")
                    config.put("DownloadRestrictions", if (mode == "block_all") 3 else 0)
                }
                // Null values remove only our known managed keys, preserving unrelated configuration.
                for (key in chromeKeys) if (!config.has(key)) config.put(key, JSONObject.NULL)
                packageControl("chromeConfiguration", pkg, config)
            }
        } else {
            val mode = policy.optString("userInstallationMode", "allow")
            if (mode == "block_unknown_sources_globally" && platform.apiLevel < 29) throw UnsupportedOperationException("global unknown-source restriction requires API 29+")
            if (policy.optString("allowlistMode") == "installable_packages") throw UnsupportedOperationException(
                "Android Device Owner has no package-name install allowlist covering all installers; use visible_user_apps, launchable_user_apps or Lock Task")
            if (policy.has("userInstallationMode")) {
                control("restriction", "no_install_apps", mode == "block_all")
                control("restriction", "no_install_unknown_sources", mode in setOf("block_unknown_sources", "block_unknown_sources_globally"))
                if (platform.apiLevel >= 29) control("restriction", "no_install_unknown_sources_globally", mode == "block_unknown_sources_globally")
            }
            if (policy.has("managedInstallationsEnabled")) control("managedInstallations", "fleet", policy.getBoolean("managedInstallationsEnabled"))
            if (policy.has("userUninstallDisabled")) control("restriction", "no_uninstall_apps", policy.getBoolean("userUninstallDisabled"))
            for (pkg in Schema.packages(policy, "blockedPackages")) packageControl("suspended", pkg, true)
            for (app in Schema.entries(policy, "packages")) {
                for (key in listOf("hidden", "suspended", "uninstallBlocked")) if (app.has(key)) packageControl(key, app.getString("packageName"), app.getBoolean(key))
            }
            val allowed = Schema.packages(policy, "allowedPackages")
            if (allowed.isNotEmpty()) {
                for (pkg in allowed) require(packages.containsKey(pkg)) { "allowed package is not installed: $pkg" }
                val method = if (policy.getString("allowlistMode") == "visible_user_apps") "hidden" else "suspended"
                for (pkg in packages.values.filter { !it.system && !it.protected }.sortedBy { it.name }) {
                    packageControl(method, pkg.name, pkg.name !in allowed)
                }
            }
            if (policy.has("defaultPermissionPolicy")) control("permissionPolicy", "device", permissionPolicy(policy.getString("defaultPermissionPolicy")))
            for (p in Schema.entries(policy, "permissions")) packageControl("permission", p.getString("packageName"), permissionState(p.getString("state")), p.getString("permission"))
        }
        val unique = linkedMapOf<String,JSONObject>()
        for (c in result) {
            val prior = unique[id(c)]
            require(prior == null || same(prior.get("desired"),c.get("desired"))) { "conflicting package policy for ${c.getString("target")}.${c.getString("kind")} in $field" }
            unique[id(c)] = c
        }
        return unique.values.toList()
    }

    /** Current complete merged policy, not execution order, determines shared ownership. */
    private fun claims(field: String, policy: JSONObject, complete: JSONObject): Map<String,List<Pair<String,JSONObject>>> {
        val snapshot = JSONObject(complete.toString()).put(field,policy)
        Schema.validateCombined(snapshot)
        val all = linkedMapOf<String,MutableList<Pair<String,JSONObject>>>()
        for (owner in Schema.fields) {
            val requested = snapshot.optJSONObject(owner) ?: JSONObject()
            val planned = try { plan(owner,requested) } catch (e: UnsupportedOperationException) {
                if (owner != "fleetDpcBrowserPolicy" || !requested.has("managedBrowser")) throw e
                plan(owner,requested,includeManagedBrowser=false)
            }
            for (c in planned) {
                val owners = all.getOrPut(id(c)) { mutableListOf() }
                val prior = owners.firstOrNull()
                require(prior == null || same(prior.second.get("desired"),c.get("desired"))) {
                    "conflicting package policy for ${c.getString("target")}.${c.getString("kind")}: ${prior?.first}=${prior?.second?.get("desired")} vs $owner=${c.get("desired") }"
                }
                owners += owner to c
            }
        }
        val browser = snapshot.optJSONObject("fleetDpcBrowserPolicy")
        val accessible = browser?.let { Schema.packages(it,"allowedBrowsers") + listOfNotNull(it.optJSONObject("managedBrowser")?.optString("packageName")) }.orEmpty()
        for (owners in all.values) for ((owner,c) in owners) require(!(c.optString("target") in accessible && c.getString("kind") in setOf("hidden","suspended") && c.get("desired") == true)) {
            "conflicting package policy for ${c.getString("target")}.${c.getString("kind")}: browser access requires false vs $owner=true"
        }
        return all
    }

    fun apply(field: String, policy: JSONObject, complete: JSONObject = JSONObject().put(field,policy)) {
        val shared = claims(field,policy,complete) // all static and device-expanded conflicts precede any mutation
        var managedFailure: UnsupportedOperationException? = null
        // Safety/type failures remain preflight failures. A managed-browser capability
        // failure must not suppress independently enforceable hide/suspend controls.
        val desired = try { plan(field, policy) } catch (e: UnsupportedOperationException) {
            if (field != "fleetDpcBrowserPolicy" || !policy.has("managedBrowser")) throw e
            val independent = plan(field, policy, includeManagedBrowser = false)
            managedFailure = e
            independent
        }
        val ledger = controls(platform.load(field)).associateBy { id(it) }.toMutableMap()
        val journals = Schema.fields.flatMap { controls(platform.load(it)) }
        for (key in (ledger.keys + desired.map { id(it) })) {
            val originals = journals.filter { id(it) == key }.map { it.get("baseline") }
            require(originals.all { same(it,originals.first()) }) { "inconsistent recovery baselines for $key; refusing to guess" }
        }
        // Restore baselines for omitted controls, including failed partial attempts.
        for (c in ledger.values) {
            // Never weaken a previous managed restriction just because its replacement
            // is unsupported. Explicit removal ({}) still restores its saved baseline.
            if (managedFailure == null || c.getString("kind") != "chromeConfiguration")
                c.put("desired",shared[id(c)]?.first()?.second?.get("desired") ?: c.get("baseline"))
        }
        for (c in desired) {
            val originals = journals.filter { id(it) == id(c) }.map { it.get("baseline") }
            require(originals.all { same(it,originals.first()) }) { "inconsistent recovery baselines for ${c.getString("target")}.${c.getString("kind")}; refusing to guess" }
            c.put("baseline", originals.firstOrNull() ?: platform.read(c))
            ledger[id(c)] = c
        }
        val saved = JSONArray(ledger.values.toList())
        platform.save(field, saved)
        var firstFailure: Exception? = null
        var readBackCount = 0
        for (c in ledger.values) {
            if (managedFailure != null && c.getString("kind") == "chromeConfiguration") continue
            try {
                platform.write(c, c.get("desired"))
                check(same(c.get("desired"), platform.read(c))) { "application policy setter/read-back mismatch: ${c.getString("kind")}/${c.getString("target")}" }
                readBackCount++
            } catch (e: Exception) {
                if (firstFailure == null) firstFailure = e else firstFailure.addSuppressed(e)
            }
        }
        firstFailure?.let {
            val message = "partial application: $readBackCount Android control(s) applied/read back; another control failed: ${it.message}"
            when (it) {
                is SecurityException -> throw SecurityException(message, it)
                is UnsupportedOperationException -> throw UnsupportedOperationException(message, it)
                else -> throw IllegalStateException(message, it)
            }
        }
        managedFailure?.let { throw UnsupportedOperationException(
            "partial application: $readBackCount Android package control(s) applied/read back; managedBrowser unsupported: ${it.message}; previous managed configuration retained", it) }
    }

    fun verify(field: String, policy: JSONObject, complete: JSONObject = JSONObject().put(field,policy)): JSONObject {
        val shared = claims(field,policy,complete)
        val wanted = plan(field, policy)
        val ledger = controls(platform.load(field))
        for (c in wanted) check(ledger.any { id(it) == id(c) && same(it.get("desired"), c.get("desired")) }) {
            "application policy requires delivery/reconciliation (new package or changed policy)"
        }
        val evidence = JSONArray()
        for (c in ledger) {
            val expected = shared[id(c)]?.first()?.second?.get("desired") ?: c.get("baseline")
            val actual = platform.read(c)
            check(same(expected, actual)) { "application policy read-back mismatch: ${c.getString("kind")}/${c.getString("target")}" }
            evidence.put(JSONObject().put("kind", c.getString("kind")).put("target", c.getString("target"))
                .put("expected", expected).put("observed", actual).apply {
                    if (c.has("permission")) put("permission", c.getString("permission"))
                    put("owners",JSONArray(shared[id(c)]?.map { it.first }.orEmpty()))
                })
        }
        val observation = JSONObject().put("scope", "android_dpm").put("controls", evidence)
        if (ledger.any { it.getString("kind") == "chromeConfiguration" }) {
            val pkg = policy.optJSONObject("managedBrowser")?.getString("packageName")
                ?: ledger.first { it.getString("kind") == "chromeConfiguration" }.getString("target")
            val page = if (pkg == "com.brave.browser") "brave://policy" else "chrome://policy"
            observation.put("browser",JSONObject().put("packageName",pkg)
                .put("delivery","completed").put("android_readback","succeeded").put("enforcement","unverified")
                .put("operation",if (policy.has("managedBrowser")) "apply" else "restore")
                .put("policy_page",page).put("verification_source","none"))
        }
        return observation
    }

    companion object {
        val chromeKeys = listOf("URLAllowlist", "URLBlocklist", "IncognitoModeAvailability", "DownloadRestrictions")
        fun permissionPolicy(value: String) = when (value) { "auto_grant" -> 1; "auto_deny" -> 2; else -> 0 }
        fun permissionState(value: String) = when (value) { "grant" -> 1; "deny" -> 2; else -> 0 }
    }
}
