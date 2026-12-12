package com.fleet.dpc.feature.configuration

import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.devicepolicy.ApplicationPolicyPlatform
import com.fleet.dpc.feature.devicepolicy.BrowserPackageVersion
import com.fleet.dpc.feature.devicepolicy.ManagedApplicationPolicies
import com.fleet.dpc.feature.devicepolicy.PolicyPackage
import com.fleet.dpc.feature.devicepolicy.PolicyVerification
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BrowserAppPoliciesTest {
    private val browser = "fleetDpcBrowserPolicy"
    private val apps = "fleetDpcAppInstallationPolicy"
    @Test fun browserKioskNeedsRealManagedLockTaskNotJustAllowlistedPackage() {
        val packages = listOf("com.android.chrome")
        assertTrue(PolicyVerification.kioskMatches(packages, packages, 1))
        assertFalse(PolicyVerification.kioskMatches(packages, packages, 0))
        assertFalse(PolicyVerification.kioskMatches(packages, packages, 2)) // screen pinning is not managed kiosk
        assertFalse(PolicyVerification.kioskMatches(packages, emptyList(), 1))
        assertTrue(PolicyVerification.kioskMatches(emptyList(), emptyList(), 0))
        assertFalse(PolicyVerification.kioskMatches(emptyList(), emptyList(), 1))
        assertThrows(IllegalArgumentException::class.java) {
            BrowserAppPolicySchema.validateCombined(JSONObject("""{"fleetDpcKiosk":{"mode":"allowlist","packageName":"com.android.chrome"},"fleetDpcBrowserPolicy":{"blockedBrowsers":["com.android.chrome"]}}"""))
        }
    }
    private class Platform : ApplicationPolicyPlatform {
        override var apiLevel = 34
        override var deviceOwner = true
        var chrome = 131
        var braveVersion = "1.97.59"
        val installed = mutableListOf(
            PolicyPackage("com.fleet.dpc", false, false, true),
            PolicyPackage("com.android.systemui", true, false, true),
            PolicyPackage("com.android.chrome", true, true, false),
            PolicyPackage("org.example.browser", false, true, false),
            PolicyPackage("org.example.app", false, false, false),
            PolicyPackage("org.example.vpn", false, false, true))
        val state = mutableMapOf<String, Any>()
        val journal = mutableMapOf<String, String>()
        var refuse = ""
        var ignore = false
        var writes = 0
        var refuseSave = false
        fun key(c: JSONObject) = c.getString("kind") + ":" + c.getString("target") + ":" + c.optString("permission")
        override fun packages() = installed.toList()
        override fun read(control: JSONObject): Any = state[key(control)] ?: when(control.getString("kind")) {
            "permission", "permissionPolicy" -> 0
            "managedInstallations" -> true
            "chromeConfiguration" -> JSONObject().apply { ManagedApplicationPolicies.chromeKeys.forEach { put(it, JSONObject.NULL) } }
            else -> false
        }
        override fun write(control: JSONObject, value: Any) {
            check(journal.isNotEmpty()) { "mutation before durable recovery state" }
            writes++
            if (control.optString("kind") == refuse) throw SecurityException("synthetic platform denial")
            if (!ignore) state[key(control)] = value
        }
        override fun load(field: String) = JSONArray(journal[field] ?: "[]")
        override fun save(field: String, controls: JSONArray) {
            check(!refuseSave) { "persistence unavailable" }
            journal[field] = controls.toString()
        }
        override fun browserVersion(packageName: String): BrowserPackageVersion? {
            if (installed.none { it.name == packageName }) return null
            return BrowserPackageVersion(if (packageName == "com.brave.browser") braveVersion else "$chrome.0.0.0",
                if (packageName == "com.brave.browser") 429705904 else 123)
        }
        fun value(kind: String, target: String, permission: String = "") = state["$kind:$target:$permission"]
    }
    private fun json(s: String) = JSONObject(s)
    private fun apply(p: Platform, field: String, raw: String): JSONObject {
        val policy = json(raw)
        val handler = ManagedApplicationPolicies(p)
        handler.apply(field, policy)
        return handler.verify(field, policy)
    }

    @Test fun browserAllowlistSuspendsOtherBrowsersNotOrdinaryAppsOrManagement() {
        val p = Platform()
        val result = apply(p, browser, """{"allowedBrowsers":["com.android.chrome"]}""")
        assertEquals(true, p.value("suspended", "org.example.browser"))
        assertEquals(false, p.value("suspended", "com.android.chrome"))
        assertNull(p.value("suspended", "org.example.app"))
        assertNull(p.value("suspended", "com.fleet.dpc"))
        assertEquals("android_dpm", result.getString("scope"))
    }

    @Test fun browserBlocklistHideAndSuspensionAreDifferentAndReversible() {
        val p = Platform()
        apply(p, browser, """{"blockedBrowsers":["org.example.browser"],"blockMethod":"hide"}""")
        assertEquals(true, p.value("hidden", "org.example.browser"))
        assertNull(p.value("suspended", "org.example.browser"))
        apply(p, browser, """{"blockedBrowsers":["org.example.browser"],"blockMethod":"suspend"}""")
        assertEquals(false, p.value("hidden", "org.example.browser"))
        assertEquals(true, p.value("suspended", "org.example.browser"))
        apply(p, browser, "{}")
        assertEquals(false, p.value("suspended", "org.example.browser"))
    }

    @Test fun newlyInstalledBrowserInvalidatesReadbackAndGetsReconciled() {
        val p = Platform()
        val policy = json("""{"allowedBrowsers":["com.android.chrome"]}""")
        val h = ManagedApplicationPolicies(p)
        h.apply(browser, policy); h.verify(browser, policy)
        p.installed += PolicyPackage("org.new.browser", false, true, false)
        assertThrows(IllegalStateException::class.java) { h.verify(browser, policy) }
        h.apply(browser, policy); h.verify(browser, policy)
        assertEquals(true, p.value("suspended", "org.new.browser"))
    }

    @Test fun browserIdentityAndProtectedTargetsAreNotGuessed() {
        for (pkg in listOf("com.fleet.dpc", "com.android.systemui", "org.example.vpn", "org.example.app", "org.missing.browser")) {
            val p = Platform()
            assertThrows(RuntimeException::class.java) { apply(p,browser,"""{"blockedBrowsers":["$pkg"]}""") }
            assertEquals(0,p.writes)
        }
    }

    @Test fun chromeURLAllowlistBlocksEverythingElseAndUsesDocumentedKeysButIsNotVerified() {
        val p = Platform()
        val policy = json("""{"managedBrowser":{"packageName":"com.android.chrome","urlAllowlist":["example.org","https://.example.net/path/"],"urlBlocklist":["blocked.org"],"incognitoDisabled":true}}""")
        val h = ManagedApplicationPolicies(p)
        h.apply(browser,policy)
        val config = p.value("chromeConfiguration","com.android.chrome") as JSONObject
        assertEquals(1,config.getInt("IncognitoModeAvailability"))
        assertEquals(listOf("blocked.org","*"),(0 until config.getJSONArray("URLBlocklist").length()).map { config.getJSONArray("URLBlocklist").getString(it) })
        assertUnverified(h.verify(browser,policy))
        h.apply(browser,JSONObject())
        val restored = p.value("chromeConfiguration","com.android.chrome") as JSONObject
        assertTrue(restored.isNull("URLBlocklist"))
        assertUnverified(h.verify(browser,JSONObject()), "restore")
    }

    @Test fun chromeDownloadPolicyIsVersionGatedAndNotAFileTypeFilter() {
        for (mode in listOf("block_apk", "block_extensions", "allow_extensions")) {
            val p = Platform()
            val extensions = if (mode.endsWith("_extensions")) ",\"extensions\":[\"apk\"]" else ""
            assertThrows(UnsupportedOperationException::class.java) {
                apply(p,browser,"""{"managedBrowser":{"packageName":"com.android.chrome","downloads":{"mode":"$mode"$extensions}}}""")
            }
            assertEquals(0,p.writes)
        }
        val p = Platform(); p.chrome=130
        val policy=json("""{"managedBrowser":{"packageName":"com.android.chrome","downloads":{"mode":"block_all"}}}""")
        val h=ManagedApplicationPolicies(p)
        assertThrows(UnsupportedOperationException::class.java) { h.apply(browser,policy) }
        p.chrome=131; h.apply(browser,policy)
        assertEquals(3,(p.value("chromeConfiguration","com.android.chrome") as JSONObject).getInt("DownloadRestrictions"))
        assertUnverified(h.verify(browser,policy))
    }

    @Test fun unsupportedBrowserOldChromeAndDefaultRoleNeverVerify() {
        for (raw in listOf(
            """{"managedBrowser":{"packageName":"org.example.browser","incognitoDisabled":true}}""",
            """{"defaultBrowser":"com.android.chrome"}""")) {
            val p=Platform()
            assertThrows(UnsupportedOperationException::class.java) { apply(p,browser,raw) }
            assertEquals(0,p.writes)
        }
        val p=Platform(); p.chrome=85
        assertThrows(UnsupportedOperationException::class.java) { apply(p,browser,"""{"managedBrowser":{"packageName":"com.android.chrome","urlBlocklist":["example.org"]}}""") }
    }

    @Test fun braveBrowserSupportsSameChromiumManagedConfigurationKeys() {
        val p=Platform()
        p.installed += PolicyPackage("com.brave.browser", true, true, false)
        val policy = json("""{"managedBrowser":{"packageName":"com.brave.browser","urlAllowlist":["example.org"],"urlBlocklist":["blocked.org"],"incognitoDisabled":true,"downloads":{"mode":"block_all"}}}""")
        val h = ManagedApplicationPolicies(p)
        h.apply(browser, policy)
        val config = p.value("chromeConfiguration", "com.brave.browser") as JSONObject
        assertEquals(1, config.getInt("IncognitoModeAvailability"))
        assertEquals(3, config.getInt("DownloadRestrictions"))
        assertUnverified(h.verify(browser, policy))
        // Removal restores original state
        h.apply(browser, JSONObject())
        val restored = p.value("chromeConfiguration", "com.brave.browser") as JSONObject
        assertTrue(restored.isNull("URLBlocklist"))
    }

    @Test fun braveBrowserUnsupportedVersionReportsUnsupported() {
        val p=Platform(); p.braveVersion="1.1.0"
        p.installed += PolicyPackage("com.brave.browser", true, true, false)
        assertThrows(UnsupportedOperationException::class.java) {
            apply(p, browser, """{"managedBrowser":{"packageName":"com.brave.browser","urlBlocklist":["example.org"]}}""")
        }
    }

    @Test fun missingManagedBrowsersReportUnsupportedWithoutInventingVersions() {
        for (pkg in listOf("com.android.chrome", "com.brave.browser")) {
            val p=Platform()
            p.installed.removeAll { it.name == pkg }
            val failure=assertThrows(UnsupportedOperationException::class.java) {
                apply(p,browser,"""{"managedBrowser":{"packageName":"$pkg","urlBlocklist":["example.org"]}}""")
            }
            assertTrue(failure.message!!.contains("not installed"))
            assertEquals(0,p.writes)
        }
    }

    @Test fun failedManagedCompatibilityStillBlocksIndependentBrowserPackagesAndReportsPartialFailure() {
        val p=Platform(); p.braveVersion="1.98.0" // no audited mapping, not an inferred engine version
        p.installed += PolicyPackage("com.brave.browser",false,true,false)
        val h=ManagedApplicationPolicies(p)
        val policy=json("""{"blockedBrowsers":["org.example.browser"],"managedBrowser":{"packageName":"com.brave.browser","urlBlocklist":["example.org"]}}""")
        val failure=assertThrows(UnsupportedOperationException::class.java) { h.apply(browser,policy) }
        assertEquals(true,p.value("suspended","org.example.browser"))
        assertNull(p.value("chromeConfiguration","com.brave.browser"))
        assertTrue(failure.message!!.contains("partial application: 1 Android package control(s) applied/read back"))
        assertThrows(UnsupportedOperationException::class.java) { h.verify(browser,policy) }
        h.apply(browser,JSONObject()); h.verify(browser,JSONObject())
        assertEquals(false,p.value("suspended","org.example.browser"))
    }

    @Test fun unsupportedManagedUpdateRetainsPreviousConfigurationUntilExplicitRemoval() {
        val p=Platform(); p.installed += PolicyPackage("com.brave.browser",false,true,false)
        val h=ManagedApplicationPolicies(p)
        val before=json("""{"managedBrowser":{"packageName":"com.brave.browser","urlBlocklist":["keep-blocked.example.org"]}}""")
        h.apply(browser,before)
        val existing=(p.value("chromeConfiguration","com.brave.browser") as JSONObject).toString()
        p.braveVersion="1.98.0"
        val edit=json("""{"blockedBrowsers":["org.example.browser"],"managedBrowser":{"packageName":"com.brave.browser","incognitoDisabled":true}}""")
        assertThrows(UnsupportedOperationException::class.java) { h.apply(browser,edit) }
        assertEquals(existing,(p.value("chromeConfiguration","com.brave.browser") as JSONObject).toString())
        assertEquals(true,p.value("suspended","org.example.browser"))
        h.apply(browser,JSONObject())
        assertTrue((p.value("chromeConfiguration","com.brave.browser") as JSONObject).isNull("URLBlocklist"))
        assertEquals(false,p.value("suspended","org.example.browser"))
        // DPM baseline restoration is not browser-side enforcement/release proof.
        assertUnverified(h.verify(browser,JSONObject()), "restore")
    }

    @Test fun supportedBraveManagedConfigurationStillDoesNotCertifyBrowserBehavior() {
        val p=Platform(); p.installed += PolicyPackage("com.brave.browser",false,true,false)
        val h=ManagedApplicationPolicies(p)
        val policy=json("""{"allowedBrowsers":["com.brave.browser"],"managedBrowser":{"packageName":"com.brave.browser","incognitoDisabled":true,"downloads":{"mode":"block_all"}}}""")
        h.apply(browser,policy)
        assertEquals(true,p.value("suspended","com.android.chrome"))
        assertEquals(true,p.value("suspended","org.example.browser"))
        val observation=h.verify(browser,policy)
        assertUnverified(observation)
        assertEquals("brave://policy",observation.getJSONObject("browser").getString("policy_page"))
    }

    @Test fun failedManagedSetterDoesNotSkipLaterIndependentPackageControls() {
        val p=Platform(); p.installed += PolicyPackage("com.brave.browser",false,true,false)
        val h=ManagedApplicationPolicies(p)
        h.apply(browser,json("""{"managedBrowser":{"packageName":"com.brave.browser","incognitoDisabled":true}}"""))
        p.refuse="chromeConfiguration"
        val edit=json("""{"blockedBrowsers":["org.example.browser"],"managedBrowser":{"packageName":"com.brave.browser","incognitoDisabled":true}}""")
        val failure=assertThrows(SecurityException::class.java) { h.apply(browser,edit) }
        assertEquals(true,p.value("suspended","org.example.browser"))
        assertTrue(failure.message!!.contains("partial application"))
        assertTrue(failure.message!!.contains("1 Android control(s) applied/read back"))
    }

    @Test fun genuinelyProtectedBraveStillFailsBeforeMutationWithTheExactReason() {
        val p = Platform()
        p.installed += PolicyPackage("com.brave.browser", false, true, true,
            setOf("active_or_always_on_vpn_provider"))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            apply(p, browser, """{"allowedBrowsers":["com.brave.browser"]}""")
        }
        assertTrue(failure.message!!.contains("active_or_always_on_vpn_provider"))
        assertEquals(0, p.writes)
    }

    @Test fun strictInstallModeRequiresExplicitManagedInstallerOptOut() {
        assertThrows(IllegalArgumentException::class.java) { SchemaValidate(apps,"""{"userInstallationMode":"block_all"}""") }
        assertThrows(IllegalArgumentException::class.java) { SchemaValidate(apps,"""{"userInstallationMode":"block_all","managedInstallationsEnabled":true}""") }
        val p=Platform()
        apply(p,apps,"""{"userInstallationMode":"block_all","managedInstallationsEnabled":false}""")
        assertEquals(true,p.value("restriction","no_install_apps"))
        assertEquals(false,p.value("managedInstallations","fleet"))
        apply(p,apps,"{}")
        assertEquals(false,p.value("restriction","no_install_apps"))
        assertEquals(true,p.value("managedInstallations","fleet"))
    }

    @Test fun unknownSourcesAndGlobalScopeAreExplicitAndDoNotToggleFleetInstallFlag() {
        val p=Platform()
        apply(p,apps,"""{"userInstallationMode":"block_unknown_sources"}""")
        assertEquals(true,p.value("restriction","no_install_unknown_sources"))
        assertEquals(false,p.value("restriction","no_install_apps"))
        assertNull(p.value("managedInstallations","fleet"))
        apply(p,apps,"""{"userInstallationMode":"block_unknown_sources_globally"}""")
        assertEquals(true,p.value("restriction","no_install_unknown_sources_globally"))
        p.apiLevel=28
        assertThrows(UnsupportedOperationException::class.java) { apply(p,apps,"""{"userInstallationMode":"block_unknown_sources_globally"}""") }
    }

    @Test fun uninstallHideSuspendAndPermissionStatesRoundTripAndRemove() {
        val p=Platform()
        apply(p,apps,"""{"userUninstallDisabled":true,"packages":[{"packageName":"org.example.app","hidden":true,"suspended":true,"uninstallBlocked":true}],"defaultPermissionPolicy":"auto_deny","permissions":[{"packageName":"org.example.browser","permission":"android.permission.CAMERA","state":"deny"}]}""")
        assertEquals(true,p.value("restriction","no_uninstall_apps"))
        assertEquals(2,p.value("permissionPolicy","device"))
        assertEquals(2,p.value("permission","org.example.browser","android.permission.CAMERA"))
        apply(p,apps,"""{"packages":[{"packageName":"org.example.app","hidden":false,"suspended":false,"uninstallBlocked":false}],"permissions":[{"packageName":"org.example.browser","permission":"android.permission.CAMERA","state":"grant"}]}""")
        assertEquals(1,p.value("permission","org.example.browser","android.permission.CAMERA"))
        apply(p,apps,"{}")
        for (kind in listOf("hidden","suspended","uninstallBlocked")) assertEquals(false,p.value(kind,"org.example.app"))
        assertEquals(0,p.value("permission","org.example.browser","android.permission.CAMERA"))
        assertEquals(0,p.value("permissionPolicy","device"))
    }

    @Test fun applicationAllowlistsHaveExplicitScopeAndProtectRecoveryPackages() {
        for ((mode,kind) in listOf("visible_user_apps" to "hidden","launchable_user_apps" to "suspended")) {
            val p=Platform()
            apply(p,apps,"""{"allowedPackages":["org.example.app"],"allowlistMode":"$mode"}""")
            assertEquals(false,p.value(kind,"org.example.app"))
            assertEquals(true,p.value(kind,"org.example.browser"))
            for (pkg in listOf("com.fleet.dpc","com.android.systemui","org.example.vpn","com.android.chrome")) assertNull(p.value(kind,pkg))
            apply(p,apps,"{}")
            assertEquals(false,p.value(kind,"org.example.browser"))
        }
        assertThrows(UnsupportedOperationException::class.java) { apply(Platform(),apps,"""{"allowedPackages":["org.example.app"],"allowlistMode":"installable_packages"}""") }
    }

    @Test fun partialFailureAndRestartRetainOriginalBaselinesAndRestoreThem() {
        val p=Platform(); p.refuse="suspended"
        val h=ManagedApplicationPolicies(p)
        val raw="""{"packages":[{"packageName":"org.example.app","hidden":true,"suspended":true}]}"""
        assertThrows(SecurityException::class.java) { h.apply(apps,json(raw)) }
        assertEquals(true,p.value("hidden","org.example.app"))
        p.refuse=""
        val restarted=ManagedApplicationPolicies(p)
        restarted.apply(apps,JSONObject()); restarted.verify(apps,JSONObject())
        assertEquals(false,p.value("hidden","org.example.app"))
        assertEquals(false,p.value("suspended","org.example.app"))
    }

    @Test fun silentSetterRefusalPersistenceFailureAndNonOwnerAreNeverVerified() {
        val p=Platform(); p.ignore=true
        assertThrows(IllegalStateException::class.java) { apply(p,apps,"""{"blockedPackages":["org.example.app"]}""") }
        p.ignore=false;p.refuseSave=true
        assertThrows(IllegalStateException::class.java) { apply(p,apps,"""{"blockedPackages":["org.example.app"]}""") }
        val no=Platform();no.deviceOwner=false
        assertThrows(UnsupportedOperationException::class.java) { apply(no,apps,"{}") }
        assertEquals(0,no.writes)
    }

    @Test fun repeatedDeliveryDoesNotReplaceOriginalUndoBaseline() {
        val p=Platform()
        repeat(3) { apply(p,apps,"""{"blockedPackages":["org.example.app"]}""") }
        repeat(3) { apply(p,apps,"{}") }
        assertEquals(false,p.value("suspended","org.example.app"))
    }

    @Test fun removalRestoresPreexistingPolicyInsteadOfAssumingUnrestrictedDefaults() {
        val p=Platform()
        p.state["hidden:org.example.app:"]=true
        p.state["permission:org.example.browser:android.permission.CAMERA"]=1
        apply(p,apps,"""{"packages":[{"packageName":"org.example.app","hidden":false}],"permissions":[{"packageName":"org.example.browser","permission":"android.permission.CAMERA","state":"deny"}]}""")
        assertEquals(false,p.value("hidden","org.example.app"))
        apply(p,apps,"{}")
        assertEquals(true,p.value("hidden","org.example.app"))
        assertEquals(1,p.value("permission","org.example.browser","android.permission.CAMERA"))
    }

    @Test fun managedChromeClearRestoresOriginalNativeOrStringConfiguration() {
        val p=Platform()
        val original=JSONObject().put("URLBlocklist", "[\"existing.example.org\"]")
            .put("URLAllowlist",JSONObject.NULL).put("IncognitoModeAvailability",0).put("DownloadRestrictions",JSONObject.NULL)
        p.state["chromeConfiguration:com.android.chrome:"]=original
        val h=ManagedApplicationPolicies(p)
        h.apply(browser,json("""{"managedBrowser":{"packageName":"com.android.chrome","incognitoDisabled":true}}"""))
        h.apply(browser,JSONObject())
        val restored=p.value("chromeConfiguration","com.android.chrome") as JSONObject
        assertEquals(original.toString(),restored.toString())
        assertUnverified(h.verify(browser,JSONObject()), "restore")
    }

    @Test fun invalidSchemasConflictsAndNullNeverBecomeControls() {
        for ((field,raw) in listOf(
            browser to """{"allowedBrowsers":["com.android.chrome"],"blockedBrowsers":["com.android.chrome"]}""",
            browser to """{"allowedBrowsers":"com.android.chrome"}""",
            browser to """{"managedBrowser":{"packageName":"com.android.chrome","urlBlocklist":["https://user:pass@example.org"]}}""",
            browser to """{"managedBrowser":{"packageName":"com.android.chrome","incognitoDisabled":"true"}}""",
            browser to """{"managedBrowser":{"packageName":"com.android.chrome","urlBlocklist":["example.org","example.org"]}}""",
            apps to """{"userUninstallDisabled":null}""",
            apps to """{"managedInstallationsEnabled":"true"}""",
            apps to """{"allowedPackages":["org.example.app"]}""",
            apps to """{"packages":[{"packageName":"org.example.app","hidden":true},{"packageName":"org.example.app","suspended":true}]}""",
            apps to """{"permissions":[{"packageName":"org.example.app","permission":"android.permission.CAMERA","state":"special"}]}""",
            apps to """{"unknownKey":true}""")) {
            assertThrows(RuntimeException::class.java) { SchemaValidate(field,raw) }
        }
        BrowserAppPolicySchema.validateCombined(json("""{"fleetDpcBrowserPolicy":{},"fleetDpcAppInstallationPolicy":{"blockedPackages":["org.example.app"]}}"""))
        assertThrows(IllegalArgumentException::class.java) { BrowserAppPolicySchema.validateCombined(json("""{"fleetDpcBrowserPolicy":{},"fleetDpcApplications":[]}""")) }
        PolicySchema.validate(json("""{"cameraDisabled":true,"fleetDpcAppInstallationPolicy":{"userUninstallDisabled":false}}"""))
        assertEquals(0,PolicySchema.resetValues(json("""{"fleetDpcBrowserPolicy":{},"fleetDpcAppInstallationPolicy":{}}""")).getJSONObject(browser).length())
    }

    @Test fun dispatcherCarriesUnsupportedEvidenceAndPartialProfileCannotClaimSuccess() {
        val p=Platform()
        val result=CommandDispatcher(applyProfile={
            val report=ProfileApplicationResult("a".repeat(64))
            report.setting("cameraDisabled","apply",true,{}, { true })
            val policy=json("""{"defaultBrowser":"com.android.chrome"}""")
            report.setting(browser,"apply",policy,{ ManagedApplicationPolicies(p).apply(browser,policy) },{ ManagedApplicationPolicies(p).verify(browser,policy) })
            report.requireVerified()
        }) { _,_,_ -> }.execute(JSONArray().put(JSONObject().put("command_type","apply_profile").put("command_uuid","test")))
            .getJSONArray("results").getJSONObject(0)
        assertEquals("error",result.getString("status"))
        assertNotEquals("policy_verified",result.getString("error_code"))
        val settings=result.getJSONObject("policy_verification").getJSONArray("settings")
        assertEquals("verified",settings.getJSONObject(0).getString("status"))
        assertEquals("unsupported",settings.getJSONObject(1).getString("status"))
    }

    private fun assertUnverified(observation: JSONObject, operation: String = "apply") {
        val b=observation.getJSONObject("browser")
        assertEquals("completed",b.getString("delivery"))
        assertEquals("succeeded",b.getString("android_readback"))
        assertEquals("unverified",b.getString("enforcement"))
        assertEquals("none",b.getString("verification_source"))
        assertEquals(operation,b.getString("operation"))
    }

    @Test fun sharedClaimsSurviveEitherExecutionAndRemovalOrderAndRestoreOriginalBaseline() {
        for (order in listOf(listOf(browser,apps),listOf(apps,browser))) for (removed in listOf(browser,apps)) for (original in listOf(false,true)) {
            val p=Platform(); val h=ManagedApplicationPolicies(p)
            p.state["suspended:org.example.browser:"]=original
            val complete=json("""{"fleetDpcBrowserPolicy":{"blockedBrowsers":["org.example.browser"]},"fleetDpcAppInstallationPolicy":{"blockedPackages":["org.example.browser"],"packages":[{"packageName":"org.example.app","hidden":true,"uninstallBlocked":true}]}}""")
            for (field in order) h.apply(field,complete.getJSONObject(field),complete)
            for (field in order) h.verify(field,complete.getJSONObject(field),complete)
            assertEquals(true,p.value("suspended","org.example.browser"))
            for (field in order) {
                val record=p.load(field).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.first { it.optString("target")=="org.example.browser" } }
                assertEquals(original,record.getBoolean("baseline"))
            }
            val remaining=JSONObject(complete.toString()).apply { remove(removed) }
            h.apply(removed,JSONObject(),remaining); h.verify(removed,JSONObject(),remaining)
            assertEquals(true,p.value("suspended","org.example.browser"))
            val owner=order.first { it!=removed }
            h.apply(owner,remaining.getJSONObject(owner),remaining)
            h.apply(owner,JSONObject(),JSONObject()); h.verify(owner,JSONObject(),JSONObject())
            assertEquals(original,p.value("suspended","org.example.browser"))
        }
    }

    @Test fun postedEmptyPackageArraysCoexistAndPopulatedIndependentRulesWork() {
        val b=json("""{"allowedBrowsers":["com.brave.browser"],"blockedBrowsers":["com.android.chrome"],"blockMethod":"suspend","managedBrowser":{"packageName":"com.brave.browser","urlAllowlist":[],"urlBlocklist":["https://www.youtube.com","https://www.facebook.com"],"incognitoDisabled":true,"downloads":{"mode":"block_all"}}}""")
        for (populated in listOf(false,true)) {
            val p=Platform();p.installed+=PolicyPackage("com.brave.browser",false,true,false)
            val a=json("""{"userInstallationMode":"block_unknown_sources","managedInstallationsEnabled":true,"userUninstallDisabled":false,"blockedPackages":[],"allowedPackages":[],"packages":[],"defaultPermissionPolicy":"prompt","permissions":[]}""")
            if(populated) a.put("packages",JSONArray().put(json("""{"packageName":"org.example.app","hidden":true,"suspended":false,"uninstallBlocked":true}""")))
            val complete=JSONObject().put(browser,b).put(apps,a)
            PolicySchema.validate(complete)
            val h=ManagedApplicationPolicies(p)
            for(field in listOf(apps,browser)) h.apply(field,complete.getJSONObject(field),complete)
            assertUnverified(h.verify(browser,b,complete))
            h.verify(apps,a,complete)
            assertEquals(true,p.value("restriction","no_install_unknown_sources"))
            if(populated) assertEquals(true,p.value("hidden","org.example.app"))
        }
    }

    @Test fun switchingBrowserAdapterRestoresOldTargetAndReportsCurrentDeliveryTarget() {
        val p=Platform();p.installed+=PolicyPackage("com.brave.browser",false,true,false)
        val h=ManagedApplicationPolicies(p)
        for (pkg in listOf("com.android.chrome","com.brave.browser","com.android.chrome")) {
            val policy=json("""{"managedBrowser":{"packageName":"$pkg","incognitoDisabled":true}}""")
            h.apply(browser,policy)
            val observation=h.verify(browser,policy)
            assertUnverified(observation)
            assertEquals(pkg,observation.getJSONObject("browser").getString("packageName"))
        }
        assertTrue((p.value("chromeConfiguration","com.brave.browser") as JSONObject).isNull("IncognitoModeAvailability"))
        h.apply(browser,JSONObject())
        assertUnverified(h.verify(browser,JSONObject()),"restore")
    }

    @Test fun ownershipTransferBeforeNewOwnerRunsRetainsSharedOriginalBaseline() {
        for (first in listOf(browser,apps)) {
            val p=Platform(); val h=ManagedApplicationPolicies(p)
            val b=json("""{"blockedBrowsers":["org.example.browser"]}""")
            val a=json("""{"blockedPackages":["org.example.browser"]}""")
            val policies=mapOf(browser to b,apps to a)
            h.apply(first,policies.getValue(first))
            val second=policies.keys.first { it!=first }
            val complete=JSONObject().put(second,policies.getValue(second))
            h.apply(first,JSONObject(),complete)
            assertEquals(true,p.value("suspended","org.example.browser"))
            h.apply(second,policies.getValue(second),complete)
            h.apply(second,JSONObject(),JSONObject())
            assertEquals(false,p.value("suspended","org.example.browser"))
        }
    }

    @Test fun explicitAndDeviceExpandedConflictsRefuseBeforePackageMutation() {
        val cases=listOf(
            """{"fleetDpcBrowserPolicy":{"allowedBrowsers":["com.android.chrome"]},"fleetDpcAppInstallationPolicy":{"packages":[{"packageName":"com.android.chrome","hidden":true}]}}""",
            """{"fleetDpcBrowserPolicy":{"allowedBrowsers":["com.android.chrome"]},"fleetDpcAppInstallationPolicy":{"packages":[{"packageName":"org.example.browser","suspended":false}]}}""",
            """{"fleetDpcBrowserPolicy":{"managedBrowser":{"packageName":"org.example.browser"}},"fleetDpcAppInstallationPolicy":{"allowedPackages":["org.example.app"],"allowlistMode":"visible_user_apps"}}"""
        )
        for (raw in cases) for (field in listOf(browser,apps)) {
            val p=Platform();val h=ManagedApplicationPolicies(p);val complete=json(raw)
            val error=assertThrows(IllegalArgumentException::class.java) { h.apply(field,complete.getJSONObject(field),complete) }
            assertTrue(error.message!!.contains("conflicting package policy"))
            assertEquals(0,p.writes)
        }
    }

    @Test fun distinctControlsAndEqualClaimsWithinOneExtensionCoexist() {
        val p=Platform();val h=ManagedApplicationPolicies(p)
        val complete=json("""{"fleetDpcBrowserPolicy":{"blockedBrowsers":["org.example.browser"],"blockMethod":"hide"},"fleetDpcAppInstallationPolicy":{"blockedPackages":["org.example.browser"],"packages":[{"packageName":"org.example.browser","suspended":true,"uninstallBlocked":true}]}}""")
        for (field in listOf(apps,browser)) h.apply(field,complete.getJSONObject(field),complete)
        for (kind in listOf("hidden","suspended","uninstallBlocked")) assertEquals(true,p.value(kind,"org.example.browser"))
    }

    @Test fun inconsistentHistoricalBaselinesRefuseRemovalInsteadOfGuessing() {
        val p=Platform(); val h=ManagedApplicationPolicies(p)
        h.apply(browser,json("""{"blockedBrowsers":["org.example.browser"]}"""))
        val conflicting=p.load(browser).getJSONObject(0).put("baseline",true)
        p.save(apps,JSONArray().put(conflicting))
        val before=p.writes
        val error=assertThrows(IllegalArgumentException::class.java) { h.apply(browser,JSONObject(),JSONObject()) }
        assertTrue(error.message!!.contains("inconsistent recovery baselines"))
        assertEquals(before,p.writes)
    }

    @Test fun pendingBrowserDispatcherAcknowledgesDeliveryButMixedFailureStaysError() {
        for (fail in listOf(false,true)) {
            val p=Platform()
            val result=CommandDispatcher(applyProfile={
                val report=ProfileApplicationResult("a".repeat(64))
                val policy=json("""{"managedBrowser":{"packageName":"com.android.chrome","incognitoDisabled":true}}""")
                val h=ManagedApplicationPolicies(p)
                report.setting(browser,"apply",policy,{ h.apply(browser,policy) },{ h.verify(browser,policy) })
                report.setting("cameraDisabled","apply",true,{ if(fail) throw SecurityException("denied") },{ true })
                assertFalse(report.verified)
                assertEquals(!fail,report.awaitingVerification)
                report.requireVerified()
            }) { _,_,_ -> }.execute(JSONArray().put(JSONObject().put("command_type","apply_profile").put("command_uuid","pending"))).getJSONArray("results").getJSONObject(0)
            assertEquals(if(fail) "error" else "acknowledged",result.getString("status"))
            assertEquals(if(fail) "ProfileApplicationException" else "policy_verification_pending",result.getString("error_code"))
            assertEquals("unverified",result.getJSONObject("policy_verification").getJSONArray("settings").getJSONObject(0).getString("status"))
        }
    }

    private fun SchemaValidate(field: String,raw: String) = BrowserAppPolicySchema.validate(field,json(raw))
}
