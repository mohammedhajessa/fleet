package com.fleet.dpc.feature.devicepolicy

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.Build
import android.os.UserManager

/** Separate file-transfer restrictions from the port-wide USB data switch. */
internal interface UsbPolicyPlatform {
    val apiLevel: Int
    val deviceOwner: Boolean
    fun ownFileTransferDisabled(): Boolean
    fun effectiveFileTransferDisabled(): Boolean
    fun setFileTransferDisabled(disabled: Boolean)
    fun canControlDataSignaling(): Boolean
    fun dataSignalingEnabled(): Boolean
    fun setDataSignalingEnabled(enabled: Boolean)
}

internal object UsbPolicy {
    const val FILE_TRANSFER = "usbFileTransferDisabled"
    const val DATA_SIGNALING = "usbDataSignalingDisabled"

    private fun requireSupported(setting: String, platform: UsbPolicyPlatform) {
        if (!platform.deviceOwner) throw UnsupportedOperationException("$setting requires Device Owner")
        when (setting) {
            FILE_TRANSFER -> {
                if (platform.apiLevel < 24) throw UnsupportedOperationException("$setting requires Android API 24 or later")
            }
            DATA_SIGNALING -> {
                if (platform.apiLevel < 31) throw UnsupportedOperationException("$setting requires Android API 31 or later")
                if (!platform.canControlDataSignaling()) throw UnsupportedOperationException("$setting is not supported on this device")
            }
            else -> throw UnsupportedOperationException("unsupported USB policy: $setting")
        }
    }

    fun apply(setting: String, disabled: Boolean, platform: UsbPolicyPlatform) {
        requireSupported(setting, platform)
        when (setting) {
            FILE_TRANSFER -> if (platform.ownFileTransferDisabled() != disabled) {
                platform.setFileTransferDisabled(disabled)
            }
            DATA_SIGNALING -> if (platform.dataSignalingEnabled() != !disabled) {
                platform.setDataSignalingEnabled(!disabled)
            }
        }
    }

    fun matches(setting: String, disabled: Boolean, platform: UsbPolicyPlatform): Boolean {
        requireSupported(setting, platform)
        return when (setting) {
            FILE_TRANSFER -> ProfileRestrictions.matches(disabled,
                platform.ownFileTransferDisabled(), platform.effectiveFileTransferDisabled())
            DATA_SIGNALING -> platform.dataSignalingEnabled() == !disabled
            else -> false
        }
    }

    /** Report disabled semantics for both fields, matching their requested booleans. */
    fun observed(setting: String, platform: UsbPolicyPlatform): Boolean {
        requireSupported(setting, platform)
        return when (setting) {
            FILE_TRANSFER -> platform.effectiveFileTransferDisabled()
            DATA_SIGNALING -> !platform.dataSignalingEnabled()
            else -> error("unsupported USB policy: $setting")
        }
    }
}

internal class AndroidUsbPolicyPlatform(
    private val dpm: DevicePolicyManager,
    private val admin: ComponentName,
    private val users: UserManager,
) : UsbPolicyPlatform {
    override val apiLevel get() = Build.VERSION.SDK_INT
    override val deviceOwner get() = dpm.isDeviceOwnerApp(admin.packageName)
    override fun ownFileTransferDisabled() = dpm.getUserRestrictions(admin).getBoolean(UserManager.DISALLOW_USB_FILE_TRANSFER)
    override fun effectiveFileTransferDisabled() = users.hasUserRestriction(UserManager.DISALLOW_USB_FILE_TRANSFER)
    override fun setFileTransferDisabled(disabled: Boolean) = ProfileRestrictions.apply(
        UsbPolicy.FILE_TRANSFER, disabled, apiLevel, deviceOwner,
        { dpm.addUserRestriction(admin, it) }, { dpm.clearUserRestriction(admin, it) })
    override fun canControlDataSignaling() =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dpm.canUsbDataSignalingBeDisabled()

    override fun dataSignalingEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            throw UnsupportedOperationException("USB data signaling requires Android API 31 or later")
        }
        return dpm.isUsbDataSignalingEnabled
    }

    override fun setDataSignalingEnabled(enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            throw UnsupportedOperationException("USB data signaling requires Android API 31 or later")
        }
        dpm.setUsbDataSignalingEnabled(enabled)
    }
}
