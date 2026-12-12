package com.fleet.dpc.feature.devicepolicy

import android.accessibilityservice.AccessibilityService
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.fleet.dpc.R
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService
import org.json.JSONObject

/** Extra, best-effort UI guard. It never changes the platform restriction or any permission. */
internal class AndroidResetAppPreferencesGuard(private val service: AccessibilityService) {
    private val guard = ResetDialogGuard()
    private val settingsPackages: Set<String> = setOf(Settings.ACTION_SETTINGS, Settings.ACTION_APPLICATION_SETTINGS)
        .mapNotNull { action ->
            val app = service.packageManager.resolveActivity(Intent(action), PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.applicationInfo
            app?.takeIf { it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 }?.packageName
        }.toSet()

    fun onEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType !in setOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) || event.packageName?.toString() !in settingsPackages) return
        try {
            val policy = policy(service)
            if (!policy.active) return
            val root = service.rootInActiveWindow ?: return
            inspect(root) { window, _ ->
                if (window.packageName != event.packageName?.toString() || window.windowId != event.windowId) return@inspect
                val requested = guard.requestCancellation(policy, window, settingsPackages, SystemClock.elapsedRealtime()) {
                    // Read the ACTIVE window and policy again. Never act on an old event's source node.
                    cancelCurrent(window)
                }
                if (requested) {
                    Log.i(TAG, "Recognized app-preferences reset dialog; requested Cancel (best effort)")
                    Toast.makeText(service, R.string.reset_preferences_cancel_requested, Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            // Guard failures must not interrupt remote capture/control, enrollment or heartbeat.
            Log.w(TAG, "App-preferences reset guard unavailable: ${e.javaClass.simpleName}")
        }
    }

    private fun cancelCurrent(previous: ResetDialogWindow): Boolean {
        val root = service.rootInActiveWindow ?: return false
        var requested = false
        inspect(root) { current, handles ->
            if (current.packageName != previous.packageName || current.windowId != previous.windowId) return@inspect
            val index = ResetAppPreferencesDialog.cancelIndex(current, settingsPackages) ?: return@inspect
            if (!policy(service).active) return@inspect // removal/false/owner loss disables it immediately
            val cancel = handles[index]
            if (!cancel.refresh()) return@inspect
            if (describe(cancel) != current.nodes[index]) return@inspect
            requested = cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return requested
    }

    /** Own and recycle every node, including the root, on all paths. Never keep UI contents. */
    @Suppress("DEPRECATION")
    private fun inspect(root: AccessibilityNodeInfo, use: (ResetDialogWindow, List<AccessibilityNodeInfo>) -> Unit) {
        val handles = mutableListOf(root)
        val depths = mutableListOf(0)
        val nodes = mutableListOf<ResetDialogNode>()
        var complete = true
        try {
            var index = 0
            while (index < handles.size) {
                val node = handles[index]
                val childCount = node.childCount
                nodes.add(describe(node))
                if (childCount > ResetAppPreferencesDialog.MAX_CHILDREN ||
                    (childCount > 0 && depths[index] >= ResetAppPreferencesDialog.MAX_DEPTH) ||
                    handles.size + childCount > ResetAppPreferencesDialog.MAX_NODES) {
                    complete = false
                    break
                }
                for (childIndex in 0 until childCount) {
                    val child = node.getChild(childIndex)
                    if (child == null) complete = false
                    else {
                        handles.add(child)
                        depths.add(depths[index] + 1)
                    }
                }
                index++
            }
            use(ResetDialogWindow(root.packageName?.toString().orEmpty(), root.windowId, nodes, complete), handles)
        } finally {
            handles.forEach { runCatching { it.recycle() } }
        }
    }

    private fun describe(node: AccessibilityNodeInfo) = ResetDialogNode(
        packageName = node.packageName?.toString().orEmpty(), viewId = node.viewIdResourceName,
        text = node.text?.toString(), visible = node.isVisibleToUser, enabled = node.isEnabled, clickable = node.isClickable,
    )

    companion object {
        private const val TAG = "FleetResetGuard"
        private const val FIELD = "fleetDpcAppsControlDisabled"

        private fun policy(context: Context): ResetGuardPolicy {
            val requested = DpcConfig.appliedConfigProfile(context)?.let { JSONObject(it).opt(FIELD) as? Boolean }
            val enrolled = DpcConfig.isEnrolled(context)
            if (!enrolled || requested != true) return ResetGuardPolicy(enrolled, false, requested, false, false)
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val owner = dpm.isDeviceOwnerApp(context.packageName)
            if (!owner) return ResetGuardPolicy(enrolled, false, requested, false, false)
            val own = dpm.getUserRestrictions(adminComponent(context)).getBoolean(UserManager.DISALLOW_APPS_CONTROL)
            val effective = (context.getSystemService(Context.USER_SERVICE) as UserManager)
                .hasUserRestriction(UserManager.DISALLOW_APPS_CONTROL)
            return ResetGuardPolicy(enrolled, owner, requested, own, effective)
        }

        /** Local readiness only. It intentionally never says the reset itself is verified blocked. */
        fun statusText(context: Context): String? = try {
            val policy = policy(context)
            if (!policy.enrolled || policy.requested != true) null
            else context.getString(when {
                !policy.active -> R.string.reset_preferences_guard_restriction_unavailable
                !FleetAccessibilityService.isEnabled() -> R.string.reset_preferences_guard_accessibility_unavailable
                else -> R.string.reset_preferences_guard_ready
            })
        } catch (_: Exception) {
            context.getString(R.string.reset_preferences_guard_check_unavailable)
        }
    }
}
