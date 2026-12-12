package com.fleet.dpc.feature.inventory

import android.app.ActivityManager
import android.content.Context

/** Keep the framework MemoryInfo filled early and read its RAM value later during JSON assembly. */
internal interface MemoryInventorySource {
    fun totalMem(): Long
}

private class AndroidMemoryInventorySource(private val memoryInfo: ActivityManager.MemoryInfo) : MemoryInventorySource {
    override fun totalMem(): Long = memoryInfo.totalMem
}

internal fun openMemoryInventory(context: Context): MemoryInventoryCollector {
    val memoryInfo = ActivityManager.MemoryInfo()
    (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memoryInfo)
    return MemoryInventoryCollector(AndroidMemoryInventorySource(memoryInfo))
}

internal class MemoryInventoryCollector(private val source: MemoryInventorySource) {
    fun ram(): String = source.totalMem().toString()
}
