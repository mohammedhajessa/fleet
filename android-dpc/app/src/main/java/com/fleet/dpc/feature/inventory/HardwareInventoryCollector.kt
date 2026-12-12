package com.fleet.dpc.feature.inventory

import android.os.Build
import org.json.JSONObject

/** Only read-only inventory inputs; enrollment identity/serial fallback stays in EnrollmentWorker. */
internal interface HardwareInventorySource {
    fun manufacturer(): String?
    fun model(): String?
    fun device(): String?
    fun supportedAbis(): Array<String>
    fun cpuCount(): Int
    fun hardware(): String?
    fun board(): String?
    fun brand(): String?
}

private class AndroidHardwareInventorySource : HardwareInventorySource {
    override fun manufacturer(): String? = Build.MANUFACTURER
    override fun model(): String? = Build.MODEL
    override fun device(): String? = Build.DEVICE
    override fun supportedAbis(): Array<String> = Build.SUPPORTED_ABIS
    override fun cpuCount(): Int = Runtime.getRuntime().availableProcessors()
    override fun hardware(): String? = Build.HARDWARE
    override fun board(): String? = Build.BOARD
    override fun brand(): String? = Build.BRAND
}

/** Calls the existing serial selection at its original position, after model and before device. */
internal fun collectHardwareInfo(serialNumber: () -> String): JSONObject =
    HardwareInventoryCollector(AndroidHardwareInventorySource()).collect(serialNumber)

internal class HardwareInventoryCollector(private val source: HardwareInventorySource) {
    fun collect(serialNumber: () -> String): JSONObject = JSONObject().apply {
        put("manufacturer", source.manufacturer())
        put("model", source.model())
        put("serial_number", serialNumber())
        put("device_name", source.device())
        put("cpu_type", source.supportedAbis().firstOrNull().orEmpty())
        put("cpu_count", source.cpuCount())
        put("hardware", source.hardware())
        put("board", source.board())
        put("brand", source.brand())
    }
}
