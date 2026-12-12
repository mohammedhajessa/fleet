package com.fleet.dpc.feature.configuration

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.heartbeat.WakeSignals
import org.json.JSONArray
import org.json.JSONObject

/**
 * Coordinates schedule state under the profile setter lock so timers cannot race
 * command removal or restoration.
 */
internal object ProfileScheduleRuntime {
    private var cachedRaw: String? = null
    private var cachedPlan: ProfileSchedulePlan? = null
    private fun identity(context: Context): String? {
        if (!DpcConfig.isEnrolled(context)) return null
        return ProfileSchedulePlan.hash(JSONArray().put(DpcConfig.serverUrl(context))
            .put(DpcConfig.deviceIdentifier(context)).put(DpcConfig.secret(context)).toString())
    }
    private fun boot(context: Context): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private fun load(context: Context, identity: String): ProfileSchedulePlan? {
        val raw = DpcConfig.profileScheduleState(context) ?: return null
        if (raw == cachedRaw) return cachedPlan?.takeIf { it.identity == identity }
        val json = JSONObject(raw)
        if (json.optString("identity") != identity) return null
        return ProfileSchedulePlan(json).also { cachedRaw = raw; cachedPlan = it }
    }

    /**
     * Handles a heartbeat schedule response under the profile setter lock:
     * validates and stores a new plan, or blocks a previous plan when the server
     * withholds one.
     */
    fun receive(context: Context, response: JSONObject, nonce: String, started: Long, received: Long) = synchronized(CommandExecutor) {
        val identity = identity(context) ?: return@synchronized
        val previous = load(context, identity)
        if (response.optBoolean("profile_schedule_blocked")) {
            reject(context)
            return@synchronized
        }
        if (response.has("profile_schedule_plan")) {
            val plan = ProfileSchedulePlan.receive(response.getJSONObject("profile_schedule_plan"), nonce, started,
                received, boot(context), identity, previous)
            // Validate every prospective policy before replacing a working plan.
            val raw = plan.json().getJSONObject("plan")
            val policies = raw.getJSONArray("states")
            for (i in 0 until policies.length()) validate(policies.getJSONObject(i).getString("profile_json"))
            validate(raw.getJSONObject("fallback").getString("profile_json"))
            val saved = plan.json()
            if (previous?.revision == plan.revision) {
                val old = previous.json()
                for (key in listOf("attempted", "application_phase", "error")) if (old.has(key)) saved.put(key, old.get(key))
            }
            DpcConfig.storeProfileScheduleState(context, saved.toString())
            DpcConfig.storeProfileScheduleRejected(context, false)
        } else if (previous != null) {
            // Downgrade, withheld plan, or unsupported server: a superseded
            // timeline must not keep opening windows. Apply the last explicit
            // fallback.
            DpcConfig.storeProfileScheduleState(context, previous.json().put("blocked", true).toString())
        }
    }

    fun reject(context: Context) = synchronized(CommandExecutor) {
        DpcConfig.storeProfileScheduleRejected(context, true)
        val identity = identity(context) ?: return@synchronized
        val previous = runCatching { load(context, identity) }.getOrNull() ?: return@synchronized
        DpcConfig.storeProfileScheduleState(context, previous.json().put("blocked", true).toString())
    }

    private fun validate(text: String) {
        if (text.isEmpty()) return
        val policy = JSONObject(text)
        PolicySchema.validate(policy, Build.VERSION.SDK_INT)
        BrowserAppPolicySchema.validateCombined(policy)
    }

    fun authorize(context: Context, checksum: String) {
        val identity = identity(context) ?: error("Device is not enrolled")
        val plan = load(context, identity)
        if (plan == null) {
            require(!DpcConfig.profileScheduleRejected(context)) { "Authenticated profile schedule was rejected" }
            return // Existing servers remain compatible until scheduling is first used.
        }
        val desired = plan.current(SystemClock.elapsedRealtime(), boot(context), identity)
        require(checksum == desired.checksum) { "Profile command is outside the current authenticated schedule state" }
    }

    fun tick(context: Context): Boolean = synchronized(CommandExecutor) {
        val identity = identity(context) ?: return@synchronized false
        val plan = load(context, identity) ?: return@synchronized false
        val state = plan.current(SystemClock.elapsedRealtime(), boot(context), identity)
        val raw = plan.json()
        val changed = ProfileScheduleApplication.applyOnce(raw, state,
            persist = { DpcConfig.storeProfileScheduleState(context, it.toString()) },
            apply = { CommandExecutor.applyScheduledProfile(context, state.command()); Unit })
        if (changed) {
            if (raw.has("error")) Log.w("FleetDpc", "Scheduled profile failed read-back (${raw.getString("error")})")
            WakeSignals.request()
        }
        changed
    }
}
