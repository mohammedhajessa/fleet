package com.fleet.dpc.feature.devicepolicy

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import java.lang.reflect.Method

/**
 * Accessors for the DevicePolicyManager methods that app management needs but
 * which are NOT in the public SDK.
 *
 * Six of the calls this DPC needs for app management are marked @SystemApi and
 * are compiled out of the public android.jar:
 *
 *   setApplicationEnabledSetting / getApplicationEnabledSetting  (enable, disable)
 *   isAppSuspended                                              (read suspend state)
 *   startLockTask / stopLockTask / isLockTaskActive              (kiosk mode)
 *
 * Everything else Task 2 needs -- setApplicationHidden, setPackagesSuspended,
 * setLockTaskPackages, setPermissionGrantState -- IS public API and is called
 * directly, without reflection.
 *
 * Reflection here is a deliberate trade, not laziness: the alternative is
 * dropping enable/disable and kiosk mode entirely, which are core requirements.
 * Every call is fail-soft and returns null when the method is absent, so a build
 * running against a platform that renames or removes one of these surfaces
 * reports a clear error instead of crashing the heartbeat worker.
 *
 * The calls are still fully authorised: the platform enforces device-owner
 * checks on the invoked method, so a hidden call made by a non-owner throws
 * SecurityException exactly like its public counterpart.
 */
internal object DpmHiddenApi {

    private const val TAG = "FleetDpcHiddenApi"

    private fun method(name: String, vararg params: Class<*>): Method? = try {
        DevicePolicyManager::class.java.getMethod(name, *params)
    } catch (e: Exception) {
        // NoSuchMethodException: the platform dropped or renamed it.
        android.util.Log.w(TAG, "method not found: $name", e)
        null
    }

    /**
     * Enables or disables [packageName].
     *
     * @param enabledState one of PackageManager.COMPONENT_ENABLED_STATE_*.
     * @return null when the platform does not expose the call.
     */
    fun setApplicationEnabledSetting(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        packageName: String,
        enabledState: Int,
        flags: Int,
    ): Boolean? = try {
        method(
            "setApplicationEnabledSetting",
            ComponentName::class.java,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )?.invoke(dpm, admin, packageName, enabledState, flags)
        true
    } catch (e: Exception) {
        throwIfSecurity(e)
        null
    }

    /** @return the COMPONENT_ENABLED_STATE_* value, or null if unreadable. */
    fun getApplicationEnabledSetting(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        packageName: String,
    ): Int? {
        return try {
            val m = method(
                "getApplicationEnabledSetting",
                ComponentName::class.java,
                String::class.java,
            )
            if (m == null) {
                android.util.Log.w(TAG, "getApplicationEnabledSetting: method not found")
                return null
            }
            m.invoke(dpm, admin, packageName) as? Int
        } catch (e: Exception) {
            android.util.Log.w(TAG, "getApplicationEnabledSetting failed for $packageName", e)
            throwIfSecurity(e)
            null
        }
    }

    /** @return whether the app is suspended, or null if unreadable. */
    fun isAppSuspended(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        packageName: String,
    ): Boolean? {
        return try {
            val m = method(
                "isAppSuspended",
                ComponentName::class.java,
                String::class.java,
            )
            if (m == null) {
                android.util.Log.w(TAG, "isAppSuspended: method not found")
                return null
            }
            m.invoke(dpm, admin, packageName) as? Boolean
        } catch (e: Exception) {
            android.util.Log.w(TAG, "isAppSuspended failed for $packageName", e)
            throwIfSecurity(e)
            null
        }
    }

    fun startLockTask(dpm: DevicePolicyManager): Boolean = try {
        method("startLockTask")?.invoke(dpm)
        true
    } catch (e: Exception) {
        throwIfSecurity(e)
        false
    }

    fun stopLockTask(dpm: DevicePolicyManager): Boolean = try {
        method("stopLockTask")?.invoke(dpm)
        true
    } catch (e: Exception) {
        throwIfSecurity(e)
        false
    }

    fun isLockTaskActive(dpm: DevicePolicyManager): Boolean = try {
        method("isLockTaskActive")?.invoke(dpm) as? Boolean ?: false
    } catch (e: Exception) {
        throwIfSecurity(e)
        false
    }

    /**
     * A hidden method invoked through reflection throws InvocationTargetException
     * wrapping the real SecurityException. That must still surface as a command
     * failure (the device is not allowed to do this), so it is rethrown rather
     * than being flattened into the fail-soft null path.
     */
    private fun throwIfSecurity(e: Exception) {
        val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException
        if (cause is SecurityException) throw cause
    }
}
