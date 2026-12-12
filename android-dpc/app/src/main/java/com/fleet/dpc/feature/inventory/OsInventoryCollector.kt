package com.fleet.dpc.feature.inventory

import android.os.Build
import org.json.JSONObject

/** Only the three consecutive OS version reads; identity and security stay with EnrollmentWorker. */
internal interface OsInventorySource {
    fun release(): String?
    fun sdkInt(): Int
    fun securityPatch(): String?
}

private class AndroidOsInventorySource : OsInventorySource {
    override fun release(): String? = Build.VERSION.RELEASE
    override fun sdkInt(): Int = Build.VERSION.SDK_INT
    override fun securityPatch(): String? = Build.VERSION.SECURITY_PATCH
}

internal fun collectOsVersionFields(json: JSONObject) {
    OsInventoryCollector(AndroidOsInventorySource()).appendVersionFields(json)
}

internal class OsInventoryCollector(private val source: OsInventorySource) {
    fun appendVersionFields(json: JSONObject) {
        json.put("android_version", source.release())
        json.put("api_level", source.sdkInt())
        json.put("security_patch_level", source.securityPatch())
    }
}
