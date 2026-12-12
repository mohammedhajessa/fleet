package com.fleet.dpc.feature.configuration

import org.json.JSONObject

/**
 * Write-ahead transition journal. A completed attempt is not retried, and a
 * setter interrupted during application is recovered on the next run.
 */
internal object ProfileScheduleApplication {
    /**
     * Applies [state] once unless the same checksum already completed. Persists
     * the `applying` phase before [apply] and records `applied` or `failed`
     * afterwards. Returns `true` when application was attempted.
     */
    fun applyOnce(saved: JSONObject, state: ProfileSchedulePlan.State,
        persist: (JSONObject) -> Unit, apply: () -> Unit): Boolean {
        if (saved.optString("attempted") == state.checksum && saved.optString("application_phase") != "applying") return false
        saved.put("attempted", state.checksum).put("application_phase", "applying").remove("error")
        persist(saved)
        try {
            apply()
            saved.put("application_phase", "applied")
        } catch (error: Exception) {
            saved.put("application_phase", "failed").put("error", error.javaClass.simpleName)
        }
        persist(saved)
        return true
    }
}
