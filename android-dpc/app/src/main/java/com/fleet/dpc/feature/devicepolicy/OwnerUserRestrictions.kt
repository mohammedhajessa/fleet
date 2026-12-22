package com.fleet.dpc.feature.devicepolicy

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.os.UserManager
import android.util.Log
import com.fleet.dpc.core.persistence.DpcConfig

/** Persistent single-user baseline, independent of server profiles and network availability. */
internal object OwnerUserRestrictions {
    private const val TAG = "FleetOwnerUsers"
    private var lastIssue: String? = null

    /** Repair drift, but never let a denied policy call stop enrollment or reporting. */
    @Synchronized fun enforce(context: Context) {
        try {
            if (!DpcConfig.isEnrolled(context)) return
            val result = enforce(AndroidOwnerUserRestrictionPlatform(context))
            val issue = when {
                !result.applicable -> null // Profile Owner/BYOD must not control the personal user.
                result.errors.isNotEmpty() -> result.errors.joinToString("; ")
                result.unsupported.isNotEmpty() -> "Android 9+ required for ${result.unsupported.joinToString()}"
                else -> null
            }
            if (issue != null && issue != lastIssue) Log.w(TAG, "Owner user restrictions incomplete: $issue")
            if (issue == null && lastIssue != null && result.fullyEnforced) Log.i(TAG, "Owner user restrictions verified")
            lastIssue = issue
        } catch (error: Exception) {
            val issue = "Cannot verify Owner user restrictions: ${error.javaClass.simpleName}"
            if (issue != lastIssue) Log.w(TAG, issue, error)
            lastIssue = issue
        }
    }

    /** Narrow platform seam: JVM tests exercise actual repair/read-back decisions. */
    internal fun enforce(platform: OwnerUserRestrictionPlatform): OwnerUserRestrictionResult {
        if (!platform.deviceOwner) return OwnerUserRestrictionResult(applicable = false)
        val errors = mutableListOf<String>()
        val unsupported = mutableListOf<String>()
        fun attempt(name: String, block: () -> Unit) {
            try { block() }
            catch (error: Exception) { errors.add("$name: ${error.javaClass.simpleName}") }
        }
        fun restriction(key: String) = attempt(key) {
            if (!platform.hasRestriction(key)) platform.addRestriction(key)
            check(platform.hasRestriction(key)) { "Android did not retain $key" }
        }

        restriction(UserManager.DISALLOW_ADD_USER)
        if (platform.apiLevel >= Build.VERSION_CODES.P) {
            // The adapter exposes Build.VERSION.SDK_INT through the test seam;
            // lint cannot infer this guard for an inlined framework constant.
            @SuppressLint("InlinedApi")
            val noUserSwitch = UserManager.DISALLOW_USER_SWITCH
            restriction(noUserSwitch)
            attempt("logout disabled") {
                if (platform.logoutEnabled()) platform.disableLogout()
                check(!platform.logoutEnabled()) { "Android still allows logout" }
            }
        } else {
            unsupported.add("DISALLOW_USER_SWITCH")
            unsupported.add("setLogoutEnabled(false)")
        }
        if (platform.apiLevel >= Build.VERSION_CODES.R) {
            attempt("user control disabled") {
                val current = platform.userControlDisabledPackages()
                if (platform.packageName !in current) {
                    platform.setUserControlDisabledPackages(current + platform.packageName)
                }
                check(platform.packageName in platform.userControlDisabledPackages()) {
                    "Android did not retain user-control protection for ${platform.packageName}"
                }
            }
        }
        return OwnerUserRestrictionResult(applicable = true, unsupported = unsupported, errors = errors)
    }
}

internal data class OwnerUserRestrictionResult(
    val applicable: Boolean,
    val unsupported: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
) {
    val fullyEnforced: Boolean get() = applicable && unsupported.isEmpty() && errors.isEmpty()
}

internal interface OwnerUserRestrictionPlatform {
    val apiLevel: Int
    val deviceOwner: Boolean
    val packageName: String
    fun hasRestriction(key: String): Boolean
    fun addRestriction(key: String)
    fun logoutEnabled(): Boolean
    fun disableLogout()
    fun userControlDisabledPackages(): List<String>
    fun setUserControlDisabledPackages(packages: List<String>)
}

private class AndroidOwnerUserRestrictionPlatform(context: Context) : OwnerUserRestrictionPlatform {
    private val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val admin = adminComponent(context)
    override val apiLevel: Int get() = Build.VERSION.SDK_INT
    override val deviceOwner: Boolean get() = dpm.isDeviceOwnerApp(admin.packageName)
    override val packageName: String = context.packageName
    override fun hasRestriction(key: String): Boolean = dpm.getUserRestrictions(admin).getBoolean(key)
    override fun addRestriction(key: String) = dpm.addUserRestriction(admin, key)
    @TargetApi(Build.VERSION_CODES.P)
    override fun logoutEnabled(): Boolean = dpm.isLogoutEnabled
    @TargetApi(Build.VERSION_CODES.P)
    override fun disableLogout() = dpm.setLogoutEnabled(admin, false)
    @TargetApi(Build.VERSION_CODES.R)
    override fun userControlDisabledPackages(): List<String> = dpm.getUserControlDisabledPackages(admin)
    @TargetApi(Build.VERSION_CODES.R)
    override fun setUserControlDisabledPackages(packages: List<String>) =
        dpm.setUserControlDisabledPackages(admin, packages)
}
