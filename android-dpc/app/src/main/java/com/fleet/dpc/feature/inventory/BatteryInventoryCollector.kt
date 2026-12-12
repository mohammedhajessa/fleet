package com.fleet.dpc.feature.inventory

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import org.json.JSONObject

/** Android reads are isolated so mapping and read order can be tested without a device. */
internal interface BatteryInventorySource {
    fun property(id: Int): Int
    fun intExtra(key: String, default: Int): Int?
    fun stringExtra(key: String): String?
    fun booleanExtra(key: String, default: Boolean): Boolean?
}

private class AndroidBatteryInventorySource(
    private val battery: BatteryManager,
    private val sticky: Intent?,
) : BatteryInventorySource {
    override fun property(id: Int): Int = battery.getIntProperty(id)
    override fun intExtra(key: String, default: Int): Int? = sticky?.getIntExtra(key, default)
    override fun stringExtra(key: String): String? = sticky?.getStringExtra(key)
    override fun booleanExtra(key: String, default: Boolean): Boolean? = sticky?.getBooleanExtra(key, default)
}

/** The same one-shot lookup and sticky broadcast, at the same point in buildOsInfo. */
internal fun collectBatteryInfo(context: Context): JSONObject {
    val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return JSONObject()
    val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    return BatteryInventoryCollector(AndroidBatteryInventorySource(bm, intent)).collect()
}

internal class BatteryInventoryCollector(private val source: BatteryInventorySource) {
    fun collect(): JSONObject = JSONObject().apply {
        put("level", source.property(BatteryManager.BATTERY_PROPERTY_CAPACITY))
        put("charging", source.property(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING)
        put("health", source.intExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1)
        put("temperature", source.intExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1)
        put("voltage", source.intExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1)
        put("technology", source.stringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "")
        put("plugged", source.intExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1)
        put("present", source.booleanExtra(BatteryManager.EXTRA_PRESENT, false) ?: false)
        put("status", source.intExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1)
        put("scale", source.intExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1)
    }
}
