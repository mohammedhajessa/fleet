package com.fleet.dpc.feature.devicepolicy

import android.app.admin.DevicePolicyManager
import android.content.ComponentName

/** Always scoped to Fleet's admin; never changes or clears the actual credential. */
internal class AndroidProfilePasswordPlatform(
    private val dpm: DevicePolicyManager,
    private val admin: ComponentName,
) : ProfilePasswordPlatform {
    override fun quality() = dpm.getPasswordQuality(admin)
    override fun setQuality(value: Int) = dpm.setPasswordQuality(admin, value)
    override fun read(field: String): Int = when (field) {
        "passwordMinimumLength" -> dpm.getPasswordMinimumLength(admin)
        "passwordMinimumLetters" -> dpm.getPasswordMinimumLetters(admin)
        "passwordMinimumUpperCase" -> dpm.getPasswordMinimumUpperCase(admin)
        "passwordMinimumLowerCase" -> dpm.getPasswordMinimumLowerCase(admin)
        "passwordMinimumNumeric" -> dpm.getPasswordMinimumNumeric(admin)
        "passwordMinimumSymbols" -> dpm.getPasswordMinimumSymbols(admin)
        "passwordMinimumNonLetter" -> dpm.getPasswordMinimumNonLetter(admin)
        "passwordHistoryLength" -> dpm.getPasswordHistoryLength(admin)
        else -> error("unsupported password requirement: $field")
    }

    override fun write(field: String, value: Int) {
        when (field) {
            "passwordMinimumLength" -> dpm.setPasswordMinimumLength(admin, value)
            "passwordMinimumLetters" -> dpm.setPasswordMinimumLetters(admin, value)
            "passwordMinimumUpperCase" -> dpm.setPasswordMinimumUpperCase(admin, value)
            "passwordMinimumLowerCase" -> dpm.setPasswordMinimumLowerCase(admin, value)
            "passwordMinimumNumeric" -> dpm.setPasswordMinimumNumeric(admin, value)
            "passwordMinimumSymbols" -> dpm.setPasswordMinimumSymbols(admin, value)
            "passwordMinimumNonLetter" -> dpm.setPasswordMinimumNonLetter(admin, value)
            "passwordHistoryLength" -> dpm.setPasswordHistoryLength(admin, value)
            else -> error("unsupported password requirement: $field")
        }
    }
}
