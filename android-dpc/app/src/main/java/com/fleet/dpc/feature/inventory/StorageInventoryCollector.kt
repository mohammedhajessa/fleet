package com.fleet.dpc.feature.inventory

import android.content.Context
import android.os.StatFs

/** Construct StatFs on the original filesDir volume early; read its metrics later in JSON order. */
internal interface StorageInventorySource {
    fun totalBytes(): Long
    fun availableBytes(): Long
}

private class AndroidStorageInventorySource(private val statFs: StatFs) : StorageInventorySource {
    override fun totalBytes(): Long = statFs.totalBytes
    override fun availableBytes(): Long = statFs.availableBytes
}

internal fun openStorageInventory(context: Context): StorageInventoryCollector {
    val storage = StatFs(context.filesDir.absolutePath)
    return StorageInventoryCollector(AndroidStorageInventorySource(storage))
}

internal class StorageInventoryCollector(private val source: StorageInventorySource) {
    fun totalStorage(): String = source.totalBytes().toString()
    fun remainingStorage(): String = source.availableBytes().toString()
}
