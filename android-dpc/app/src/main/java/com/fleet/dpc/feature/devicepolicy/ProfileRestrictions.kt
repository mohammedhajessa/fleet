package com.fleet.dpc.feature.devicepolicy

import android.os.UserManager

/** AMAPI names mapped to public DevicePolicyManager user restrictions, not adapter toggles. */
internal object ProfileRestrictions {
    fun matches(expected: Boolean, adminValue: Boolean, effectiveValue: Boolean): Boolean =
        expected == adminValue && expected == effectiveValue

    fun key(setting: String, apiLevel: Int, deviceOwner: Boolean): String? = when (setting) {
        "usbFileTransferDisabled" -> {
            if (!deviceOwner) throw UnsupportedOperationException("$setting requires Device Owner")
            UserManager.DISALLOW_USB_FILE_TRANSFER
        }
        "networkResetDisabled", "fleetDpcAppsControlDisabled" -> {
            if (!deviceOwner) throw UnsupportedOperationException("$setting requires Device Owner")
            if (setting == "networkResetDisabled") UserManager.DISALLOW_NETWORK_RESET else UserManager.DISALLOW_APPS_CONTROL
        }
        "factoryResetDisabled" -> {
            if (!deviceOwner) throw UnsupportedOperationException("factoryResetDisabled requires Device Owner")
            UserManager.DISALLOW_FACTORY_RESET
        }
        "bluetoothDisabled" -> {
            if (apiLevel < 26) throw UnsupportedOperationException("bluetoothDisabled requires Android API 26 or later")
            if (!deviceOwner) throw UnsupportedOperationException("bluetoothDisabled requires Device Owner")
            UserManager.DISALLOW_BLUETOOTH
        }
        "setWallpaperDisabled" -> UserManager.DISALLOW_SET_WALLPAPER
        "funDisabled" -> UserManager.DISALLOW_FUN
        "fleetDpcDebuggingDisabled" -> UserManager.DISALLOW_DEBUGGING_FEATURES
        else -> null // In particular, bluetoothContactSharingDisabled is a different DPM policy.
    }

    /** Use the same mapping for both enabling and clearing a managed restriction. */
    fun apply(setting: String, disabled: Boolean, apiLevel: Int, deviceOwner: Boolean,
        addRestriction: (String) -> Unit, clearRestriction: (String) -> Unit) {
        val restriction = key(setting, apiLevel, deviceOwner)
            ?: throw UnsupportedOperationException("unsupported profile user restriction: $setting")
        if (disabled) addRestriction(restriction) else clearRestriction(restriction)
    }
}
