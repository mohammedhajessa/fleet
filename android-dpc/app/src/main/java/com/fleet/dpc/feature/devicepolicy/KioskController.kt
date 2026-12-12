package com.fleet.dpc.feature.devicepolicy

import org.json.JSONArray
import org.json.JSONObject

internal interface KioskPlatform {
    val startsEnabled: Boolean get() = KioskAvailability.NEW_STARTS_ENABLED
    val now: Long
    val bootId: Long
    val elapsed: Long
    fun diagnostics(): JSONObject = JSONObject()
    fun isLockTaskPermitted(packageName: String): Boolean
    fun foregroundPackage(): String?
    fun load(): JSONObject
    fun save(value: JSONObject)
    fun preflight(policy: KioskPolicy?)
    fun allowed(): List<String>
    fun features(): Int
    fun state(): Int // public ActivityManager: NONE=0, LOCKED=1, PINNED=2
    fun enteredPackage(): String?
    fun clearAttribution()
    fun setAllowed(packages: List<String>)
    fun setFeatures(features: Int)
    fun launch(packageName: String)
    fun home()
    fun pause()
}

internal class KioskOperationException(val code: String, message: String, cause: Exception? = null) :
    IllegalStateException("$code: $message", cause)

/** All callers are serialized by AndroidKiosk. Journal is committed BEFORE Android mutations. */
internal class KioskController(private val p: KioskPlatform) {
    private var j = p.load()
    private fun save() = p.save(j)
    private fun wanted() = j.optJSONObject("policy")?.let { KioskPolicy.fromJournal(it) }
    private fun owner() = j.optString("owner", "none")
    private var diagnostic = JSONObject()
    private var stage = "preflight"
    private fun begin(target: String?) {
        diagnostic = JSONObject().put("command_id", j.optString("last_command_uuid"))
            .put("target_package", target ?: JSONObject.NULL)
            .put("lock_task_packages_before", runCatching { JSONArray(p.allowed()) }.getOrNull())
            .put("lock_task_features_before", runCatching { p.features() }.getOrNull())
            .put("lock_task_state_before", p.state())
        stage = "preflight"
    }
    private fun capture() {
        val facts = p.diagnostics()
        facts.keys().forEach { key -> diagnostic.put(key, facts.get(key)) }
        diagnostic.put("kiosk_journal_owner", owner()).put("kiosk_journal_phase", j.optString("phase", "idle"))
        j.put("diagnostics", diagnostic)
    }
    private fun failure(e: Exception): KioskOperationException {
        val code = (e as? KioskOperationException)?.code ?: "kiosk_$stage"
        if (!diagnostic.has("failure_code")) {
            diagnostic.put("failure_stage", stage).put("failure_reason", e.message).put("failure_code", code)
                .put("lock_task_state_after", p.state()).put("foreground_package", p.foregroundPackage() ?: JSONObject.NULL)
            if (!diagnostic.has("lock_task_packages_after"))
                diagnostic.put("lock_task_packages_after", runCatching { JSONArray(p.allowed()) }.getOrNull())
            if (!diagnostic.has("lock_task_features_after"))
                diagnostic.put("lock_task_features_after", runCatching { p.features() }.getOrNull())
            if (stage == "allowlist_application") diagnostic.put("policy_application_result", "failed: ${e.message}")
        }
        capture(); save()
        return e as? KioskOperationException ?: KioskOperationException(code, e.message.orEmpty(), e)
    }
    private fun await(test: () -> Boolean) {
        repeat(40) { if (test()) return; p.pause() }
        check(test()) { "Android Lock Task read-back/package attribution did not confirm the requested state" }
    }
    fun verified(policy: KioskPolicy): Boolean = p.state() == 1 &&
        p.enteredPackage() in policy.packages && p.foregroundPackage() in policy.packages &&
        p.allowed().toSet() == policy.packages.toSet() && p.features() == policy.features
    fun verifiedWithDiagnostics(policy: KioskPolicy): Pair<Boolean, String> {
        val state = p.state()
        val entered = p.enteredPackage()
        val allowed = p.allowed().toSet()
        val features = p.features()
        val foreground = p.foregroundPackage()
        val reasons = mutableListOf<String>()
        if (state != 1) reasons.add("lock_task_state=$state (expected 1=LOCKED)")
        if (entered !in policy.packages) reasons.add("entered_package=${entered ?: "null"} not in ${policy.packages}")
        if (allowed != policy.packages.toSet()) reasons.add("allowed=$allowed != expected=${policy.packages.toSet()}")
        if (features != policy.features) reasons.add("features=$features != expected=${policy.features}")
        if (foreground !in policy.packages) reasons.add("foreground=${foreground ?: "unavailable"} not in ${policy.packages}")
        if (reasons.isEmpty()) return true to "all checks passed"
        return false to reasons.joinToString("; ") + " | foreground=${foreground ?: "unavailable"}"
    }

    private fun verifyLaunch(policy: KioskPolicy) {
        val started = p.elapsed
        // Observe asynchronous activity/callback transitions off the main thread. Both
        // monotonic deadline and attempt cap are required (including a broken clock).
        for (attempt in 1..101) {
            val (ok, detail) = verifiedWithDiagnostics(policy)
            val foreground = p.foregroundPackage()
            diagnostic.put("verification_attempts", attempt).put("verification_elapsed_ms", p.elapsed - started)
                .put("lock_task_state_after", p.state()).put("foreground_package", foreground ?: JSONObject.NULL)
                .put("entered_package", p.enteredPackage() ?: JSONObject.NULL)
            j.put("verification_detail", detail)
            if (ok && foreground == policy.launcher && p.enteredPackage() == policy.launcher) return
            if (attempt == 101 || p.elapsed - started >= 10_000) break
            p.pause()
        }
        val wrong = p.state() == 1 && (p.enteredPackage()?.let { it != policy.launcher } == true ||
            p.foregroundPackage()?.let { it != policy.launcher } == true)
        throw KioskOperationException(if (wrong) "kiosk_wrong_foreground" else "kiosk_verification_timeout",
            j.optString("verification_detail") + "; expected launch package=${policy.launcher}")
    }

    fun command(uuid: String, payload: JSONObject): JSONObject {
        require(uuid.isNotBlank()) { "missing command UUID" }
        // A lost results POST must not convert a successful start into a replay failure.
        // Return the immutable outcome, never re-execute it. Heartbeat remains current state.
        j.optJSONObject("results")?.optJSONObject(uuid)?.let { cached ->
            require(cached.getString("payload") == payload.toString()) { "duplicate UUID with conflicting payload" }
            check(cached.optString("status") == "acknowledged") { "duplicate failed kiosk command: ${cached.optString("error")}" }
            return cached.getJSONObject("state")
        }
        val policy = KioskPolicy.parse(payload)
        val issued = payload.getLong("issued_at")
        val expires = payload.getLong("expires_at")
        KioskCommandTiming.validate(issued, expires, p.now)
        require(issued > j.optLong("last_issued", 0) && uuid != j.optString("revision")) { "duplicate/out-of-order kiosk command" }
        require(payload.getString("expected_revision") == j.optString("revision", "0")) { "kiosk state changed; refresh before sending another command" }
        if (owner() == "profile" || j.has("profile_pending")) throw KioskOperationException("kiosk_profile_conflict",
            "persistent fleetDpcKiosk owns this device; update/remove that profile first")
        val until = if (policy == null) 0 else payload.getLong("session_expires_at")
        require(policy == null || until > p.now && until - issued in 1..86_400_000) { "invalid temporary kiosk expiry" }
        j.put("last_issued", issued).put("revision", uuid).put("last_command_uuid", uuid)
        save() // Consume even a partially executed command; never replay a launch after a crash.
        begin(policy?.launcher)
        try {
            if (policy != null && !p.startsEnabled)
                throw KioskOperationException("kiosk_disabled", KioskAvailability.DISABLED_REASON)
            p.preflight(policy)
            require(policy == null || p.bootId >= 0) { "temporary kiosk requires a readable Android boot counter" }
            if (policy == null) { stage = "exit"; release() } else apply(policy, "temporary", until)
            capture()
            j.remove("error"); save()
        } catch (e: Exception) {
            val error = failure(e)
            j.put("error", e.message)
            cache(uuid, payload, "error", null, e.message.orEmpty())
            save(); throw error
        }
        val state = report()
        cache(uuid, payload, "acknowledged", state, "")
        save()
        return state
    }

    private fun cache(uuid: String, payload: JSONObject, status: String, state: JSONObject?, error: String) {
        val results = j.optJSONObject("results") ?: JSONObject()
        // Bounded by recent execution order, not hash-map iteration order.
        val prior = j.optJSONArray("result_order") ?: JSONArray()
        val order = (0 until prior.length()).map { prior.getString(it) }.filter { it != uuid }.toMutableList()
        order.add(uuid)
        while (order.size > 32) results.remove(order.removeAt(0))
        results.put(uuid, JSONObject().put("payload", payload.toString()).put("status", status).put("state", state).put("error", error))
        j.put("results", results).put("result_order", JSONArray(order))
    }

    fun profile(policy: KioskPolicy?) {
        // Do not adopt a temporary session or reserve a new persistent policy while
        // paused. Already-owned persistent intent may still reconcile and recover.
        if (policy != null && !p.startsEnabled &&
            !(owner() == "profile" && wanted() == policy && j.has("baseline")))
            throw KioskOperationException("kiosk_disabled", KioskAvailability.DISABLED_REASON)
        j.put("profile_reconciliation_event", if (policy == null && owner() == "temporary")
            "mode_none_preserved_temporary" else if (policy == null) "profile_removed" else "persistent_policy_applied")
        if (policy != null && (wanted() != policy || owner() != "profile" || !verified(policy))) {
            if (j.optJSONObject("profile_pending")?.let { KioskPolicy.fromJournal(it) } != policy)
                j.put("revision", java.util.UUID.randomUUID().toString())
            // Reserve policy ownership even if a target is missing/disabled. Dashboard must
            // not become a second source of truth while the persistent profile is failing.
            j.put("profile_pending", policy.json()); save()
        }
        try {
            diagnostic = j.optJSONObject("diagnostics") ?: JSONObject()
            if (policy != null || owner() != "temporary") begin(policy?.launcher)
            p.preflight(policy)
            // Removal must not tear down an unrelated temporary session.
            if (policy == null) {
                if (j.has("profile_pending") || owner() == "profile") j.put("revision", java.util.UUID.randomUUID().toString())
                j.remove("profile_pending"); save()
                if (owner() == "profile" || owner() == "none" && j.has("baseline")) release()
            } else {
                apply(policy, "profile", 0)
                j.remove("profile_pending")
            }
            if (policy != null || owner() != "temporary") capture()
            j.remove("error"); save()
        } catch (e: Exception) { val error = failure(e); j.put("error", error.message); save(); throw error }
    }

    private fun apply(policy: KioskPolicy, owner: String, until: Long) {
        if (wanted() == policy && verified(policy)) {
            j.put("owner", owner).put("until", until).put("boot_id", p.bootId); save(); return
        }
        if (!j.has("baseline")) {
            check(p.state() == 0) { "unowned managed Lock Task or Screen Pinning is active; refusing to adopt it" }
            j.put("baseline", JSONObject().put("packages", JSONArray(p.allowed())).put("features", p.features()))
        }
        val previous = JSONObject(j.toString())
        val priorPolicy = wanted()
        check(p.state() == 0 || p.enteredPackage() in (priorPolicy?.packages ?: emptyList())) {
            "active Lock Task attribution is not owned by this journal; refusing to modify it"
        }
        j.put("policy", policy.json()).put("owner", owner).put("until", until).put("boot_id", p.bootId).put("phase", "applying")
        save()
        try {
            // Removing the locked package exits its managed tasks (public DPM API, API23+).
            if (p.state() != 0) { p.setAllowed(emptyList()); await { p.state() == 0 } }
            p.clearAttribution()
            stage = "allowlist_application"
            diagnostic.put("lock_task_packages_expected", JSONArray(policy.packages))
                .put("lock_task_features_expected", policy.features)
            // Android 14+ compound LockTaskPolicy drops an empty/NONE policy.
            // Features-first can therefore recreate the packages with default bits
            // (GLOBAL_ACTIONS=16), losing the requested NONE=0. Packages must be first.
            p.setAllowed(policy.packages)
            p.setFeatures(policy.features)
            val actualPackages = p.allowed()
            val actualFeatures = p.features()
            diagnostic.put("lock_task_packages_after", JSONArray(actualPackages))
                .put("lock_task_features_after", actualFeatures)
            if (actualPackages.toSet() != policy.packages.toSet() || actualFeatures != policy.features) {
                throw KioskOperationException(if (actualPackages.toSet() != policy.packages.toSet())
                    "kiosk_packages_readback_mismatch" else "kiosk_features_readback_mismatch",
                    "DevicePolicyManager policy mismatch: packages_expected=${policy.packages}, packages_actual=$actualPackages; " +
                        "features_expected=${policy.features}, features_actual=$actualFeatures")
            }
            diagnostic.put("policy_application_result", "verified")
            stage = "permission_denied"
            val permitted = policy.packages.all { p.isLockTaskPermitted(it) }
            diagnostic.put("is_lock_task_permitted", permitted)
            check(permitted) { "Android denied Lock Task after allowlist application; effective=${p.allowed()}" }
            stage = "activity_launch"
            p.launch(policy.launcher)
            diagnostic.put("activity_launch_outcome", "startActivity_returned")
            stage = "verification"
            verifyLaunch(policy)
            check(owner != "temporary" || p.now < until && p.bootId == j.optLong("boot_id")) {
                "temporary session expired or rebooted during verification"
            }
            j.put("phase", "active"); capture(); save()
        } catch (e: Exception) {
            val original = failure(e)
            val detail = j.optString("verification_detail")
            // Retain the prior owner/baseline. Restoration failure remains a durable recovery job.
            j = previous
            j.put("verification_detail", detail).put("diagnostics", diagnostic)
            j.put("rollback_policy", policy.json())
            j.put("phase", "recovering"); save()
            try {
                val prior = wanted()
                val ownedPackages = policy.packages + (prior?.packages ?: emptyList())
                check(p.state() == 0 || p.enteredPackage() in ownedPackages ||
                    p.enteredPackage() == null && p.foregroundPackage() in ownedPackages && p.allowed().all { it in ownedPackages }) {
                    "rollback refused: another package owns the active Lock Task"
                }
                if (prior == null || owner() == "temporary" && p.now >= j.optLong("until")) release() else {
                    p.setAllowed(emptyList()); await { p.state() == 0 }
                    p.clearAttribution(); p.setAllowed(prior.packages); p.setFeatures(prior.features)
                    check(p.allowed().toSet() == prior.packages.toSet() && p.features() == prior.features &&
                        prior.packages.all { p.isLockTaskPermitted(it) }) { "prior policy permission/read-back failed during rollback" }
                    p.launch(prior.launcher)
                    await { verified(prior) }; j.put("phase", "active"); j.remove("rollback_policy"); save()
                }
                diagnostic.put("rollback_result", "verified")
            } catch (rollback: Exception) {
                diagnostic.put("rollback_result", "failed: ${rollback.message}")
                j.put("error", "rollback pending: ${rollback.message}")
            }
            capture(); save(); throw original
        }
    }

    private fun release() {
        val baseline = j.optJSONObject("baseline") ?: run {
            check(p.state() == 0) { "no owned kiosk baseline: refusing to clear another policy's Lock Task" }; return
        }
        val rollbackPackages = j.optJSONObject("rollback_policy")?.let { KioskPolicy.fromJournal(it).packages } ?: emptyList()
        val ownedPackages = (wanted()?.packages ?: emptyList()) + rollbackPackages
        check(p.state() == 0 || p.enteredPackage() in ownedPackages ||
            p.enteredPackage() == null && p.foregroundPackage() in ownedPackages && p.allowed().all { it in ownedPackages }) {
            "exit refused: active package is not owned by this journal"
        }
        j.put("phase", "releasing"); save()
        p.setAllowed(emptyList())
        await { p.state() == 0 }
        val a = baseline.getJSONArray("packages")
        val packages = (0 until a.length()).map { a.getString(it) }
        // Clearing packages may delete the compound policy and reset its features.
        // Restore packages first so the final feature setter is not discarded.
        p.setAllowed(packages); p.setFeatures(baseline.getInt("features"))
        check(p.features() == baseline.getInt("features") && p.allowed().toSet() == packages.toSet() && p.state() == 0) { "baseline restoration was not verified" }
        p.home()
        p.clearAttribution()
        j.put("restored", baseline).put("owner", "none").put("phase", "idle").put("until", 0)
        j.remove("policy"); j.remove("baseline"); j.remove("rollback_policy"); save()
    }

    fun recover(reboot: Boolean = false) {
        try {
            if (j.optString("phase") == "releasing" || owner() == "temporary" &&
                (reboot || p.bootId < 0 || p.bootId != j.optLong("boot_id", -1) || p.now >= j.optLong("until"))) {
                release(); j.put("revision", "expired:${j.optString("revision", "0")}"); save()
            } else if (j.has("baseline") && wanted() == null) {
                release()
            }
            if (j.has("profile_pending")) {
                if (!reboot && p.now < j.optLong("next_recovery_at")) return
                profile(KioskPolicy.fromJournal(j.getJSONObject("profile_pending")))
            } else wanted()?.let { policy ->
                if (!reboot && p.now < j.optLong("next_recovery_at")) return
                p.preflight(policy)
                if (!verified(policy)) {
                    begin(policy.launcher)
                    apply(policy, owner(), j.optLong("until"))
                }
            }
            j.remove("next_recovery_at")
            j.remove("error"); save()
        } catch (e: Exception) { j.put("error", "kiosk recovery failed: ${e.message}").put("next_recovery_at", p.now + 30_000); save() }
    }

    fun matches(policy: KioskPolicy?): Boolean {
        if (j.has("profile_pending")) return false
        if (policy != null) return owner() == "profile" && wanted() == policy && verified(policy)
        if (owner() == "temporary") return true // profile removal cannot remove Dashboard ownership
        if (owner() == "profile" || p.state() != 0 || j.has("baseline")) return false
        val baseline = j.optJSONObject("restored") ?: return true
        val a = baseline.getJSONArray("packages")
        return p.features() == baseline.getInt("features") && p.allowed().toSet() == (0 until a.length()).map { a.getString(it) }.toSet()
    }

    fun report(): JSONObject {
        val policy = wanted()
        return JSONObject().put("protocol", 1).put("revision", j.optString("revision", "0"))
            .put("starts_enabled", p.startsEnabled)
            .put("owner", if (j.has("profile_pending")) "profile" else owner()).put("mode", policy?.mode ?: "none")
            .put("phase", if (j.has("profile_pending")) "profile_pending" else j.optString("phase", "idle")).put("lock_task_state", p.state())
            .put("confirmed", !j.has("profile_pending") && if (policy == null) p.state() == 0 && !j.has("baseline") else verified(policy))
            .put("locked_package", if (p.state() == 1) p.enteredPackage() else JSONObject.NULL)
            .put("active_package", p.foregroundPackage() ?: JSONObject.NULL)
            .put("allowed_packages", JSONArray(p.allowed())).put("features", p.features())
            .put("session_expires_at", j.optLong("until")).put("observed_at", p.now)
            .put("last_command_uuid", j.optString("last_command_uuid")).put("error", j.optString("error"))
            .put("last_result_uuid", j.optString("last_result_uuid")).put("last_result_status", j.optString("last_result_status"))
            .put("last_result_error", j.optString("last_result_error"))
            .put("verification_detail", j.optString("verification_detail"))
            .put("diagnostics", j.optJSONObject("diagnostics") ?: JSONObject())
            .put("profile_reconciliation_event", j.optString("profile_reconciliation_event"))
            .put("last_result_at", j.optLong("last_result_at"))
            .put("last_result_error_code", j.optString("last_result_error_code"))
    }
}
