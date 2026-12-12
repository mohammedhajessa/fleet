package com.fleet.dpc.feature.devicepolicy

import java.util.Locale

/** An in-memory, bounded description of ONE active Settings window. Never uploaded or persisted. */
internal data class ResetDialogNode(
    val packageName: String,
    val viewId: String?,
    val text: String?,
    val visible: Boolean = true,
    val enabled: Boolean = true,
    val clickable: Boolean = false,
)

internal data class ResetDialogWindow(
    val packageName: String,
    val windowId: Int,
    val nodes: List<ResetDialogNode>,
    val complete: Boolean = true,
)

internal data class ResetGuardPolicy(
    val enrolled: Boolean,
    val deviceOwner: Boolean,
    val requested: Boolean?,
    val ownRestriction: Boolean,
    val effectiveRestriction: Boolean,
) {
    val active: Boolean get() = enrolled && deviceOwner && requested == true && ownRestriction && effectiveRestriction
}

/**
 * Deliberately narrow ENGLISH dialog recognition, not a Settings blocklist.
 * A title alone, a Settings search result or a generic Reset button is insufficient.
 * Unknown/localized/custom OEM layouts are left alone rather than risking another action.
 */
internal object ResetAppPreferencesDialog {
    const val MAX_NODES = 160
    const val MAX_DEPTH = 16
    const val MAX_CHILDREN = 40
    const val MAX_TEXT_LENGTH = 4096

    private fun normalized(text: String?): String = text.orEmpty().lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun role(node: ResetDialogNode, window: ResetDialogWindow, role: String): Boolean {
        if (!node.visible || node.packageName != window.packageName) return false
        val id = node.viewId ?: return false
        val providers = setOf("android", window.packageName, "oplus", "com.oplus", "com.oneplus")
        return id.substringBefore(":id/") in providers && id.substringAfter(":id/", "") == role
    }

    private fun resetMessage(text: String?): Boolean {
        val value = normalized(text)
        if (!("reset all preferences" in value || "reset preferences for" in value)) return false
        // Require the distinctive app-preferences description, not network/factory reset copy.
        return "disabled apps" in value && "notifications" in value &&
            ("default applications" in value || "default apps" in value) &&
            ("permission restrictions" in value || "background data restrictions" in value)
    }

    /** Only the safe negative Cancel control can be returned. Never the positive reset control. */
    fun cancelIndex(window: ResetDialogWindow, trustedSettingsPackages: Set<String>): Int? {
        if (window.packageName !in trustedSettingsPackages || window.windowId < 0 || !window.complete ||
            window.nodes.size > MAX_NODES || window.nodes.any { (it.text?.length ?: 0) > MAX_TEXT_LENGTH }) return null
        if (window.nodes.count { role(it, window, "alertTitle") && normalized(it.text) == "reset app preferences" } != 1) return null
        if (window.nodes.none { role(it, window, "message") && resetMessage(it.text) }) return null
        if (window.nodes.count { role(it, window, "button1") && it.enabled && it.clickable &&
                normalized(it.text) in setOf("reset", "reset apps", "reset app preferences") } != 1) return null
        val cancels = window.nodes.indices.filter { index ->
            val node = window.nodes[index]
            role(node, window, "button2") && node.enabled && node.clickable && normalized(node.text) == "cancel"
        }
        return cancels.singleOrNull()
    }
}

/** Successful ACTION_CLICK means cancellation was requested, NOT that prevention was proven. */
internal class ResetDialogGuard {
    private var lastWindow: Int? = null
    private var lastAttempt: Long? = null

    fun requestCancellation(policy: ResetGuardPolicy, window: ResetDialogWindow, trustedSettingsPackages: Set<String>,
        nowElapsed: Long, cancel: (Int) -> Boolean): Boolean {
        if (!policy.active) return false
        val index = ResetAppPreferencesDialog.cancelIndex(window, trustedSettingsPackages) ?: return false
        val previous = lastAttempt
        if (lastWindow == window.windowId && previous != null && nowElapsed >= previous && nowElapsed - previous < 500) return false
        lastWindow = window.windowId
        lastAttempt = nowElapsed
        return cancel(index)
    }
}
