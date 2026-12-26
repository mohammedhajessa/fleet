package com.fleet.dpc.feature.inventory

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import org.json.JSONObject

/** The radio accessors are separate so a denial of one field does not suppress the others. */
internal interface TelephonyInventorySource {
    fun imei(): String?
    fun meid(): String?
    fun carrierName(): String?
    fun phoneNumber(): String?
    fun iccid(): String?
}

private class AndroidTelephonyInventorySource(
    private val context: Context,
    private val tm: TelephonyManager,
) : TelephonyInventorySource {
    // IMEI: older Android accepts READ_PHONE_STATE; Android 10+ also allows
    // eligible managed callers without the signature/privileged grant. Defer
    // to the platform; the collector isolates denials and keeps its fallback.
    @SuppressLint("MissingPermission")
    override fun imei(): String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tm.imei else ""

    // MEID has a separate platform authorization check and may be absent even
    // when IMEI is available. Do not require the privileged grant locally.
    @SuppressLint("MissingPermission")
    override fun meid(): String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tm.meid else ""

    override fun carrierName(): String? = tm.networkOperatorName

    @SuppressLint("MissingPermission")
    override fun phoneNumber(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                val subNum = sm?.getPhoneNumber(SubscriptionManager.DEFAULT_SUBSCRIPTION_ID)
                if (!subNum.isNullOrBlank()) return subNum
            } catch (e: SecurityException) {
                Log.w("FleetDpc", "could not read SubscriptionManager phone number", e)
            }
        }
        return try {
            @Suppress("DEPRECATION")
            tm.line1Number
        } catch (e: SecurityException) {
            // Applicable privileges vary by Android version and subscription.
            Log.w("FleetDpc", "could not read line1Number", e)
            null
        }
    }

    // ICCID: use the same SIM accessor for authorized management callers.
    // A missing SIM or denied identifier must not discard the other fields.
    @SuppressLint("MissingPermission")
    override fun iccid(): String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) tm.simSerialNumber else ""
}

/** Retains the EnrollmentWorker's property reader and fallback policy, without changing its callers. */
internal fun collectTelephonyInfo(
    context: Context,
    getSystemProperty: (String) -> String,
    firstNonUnknown: (String, String) -> String,
): JSONObject {
    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    if (tm == null) return JSONObject()
    return TelephonyInventoryCollector(AndroidTelephonyInventorySource(context, tm), getSystemProperty, firstNonUnknown).collect()
}

internal class TelephonyInventoryCollector(
    private val source: TelephonyInventorySource,
    private val getSystemProperty: (String) -> String,
    private val firstNonUnknown: (String, String) -> String,
    private val warn: (String, Exception) -> Unit = { message, error -> Log.w("FleetDpc", message, error) },
) {
    fun collect(): JSONObject {
        // Preserve each independent catch and its logging (including the silent carrier fallback).
        val imei = try {
            source.imei() ?: ""
        } catch (e: Exception) {
            warn("could not read IMEI", e)
            ""
        }.ifBlank { firstNonUnknown(getSystemProperty("ril.gsm.imei"), getSystemProperty("persist.radio.imei")) }
        val meid = try {
            source.meid() ?: ""
        } catch (e: Exception) {
            warn("could not read MEID", e)
            ""
        }
        val carrierName = try {
            source.carrierName() ?: ""
        } catch (e: Exception) {
            ""
        }.ifBlank { getSystemProperty("gsm.operator.alpha") }
        val phoneNumber = try {
            source.phoneNumber() ?: ""
        } catch (e: Exception) {
            warn("could not read line1Number", e)
            ""
        }
        val iccid = try {
            source.iccid() ?: ""
        } catch (e: Exception) {
            warn("could not read SIM serial", e)
            ""
        }
        if (imei.isBlank() && meid.isBlank() && carrierName.isBlank() &&
            phoneNumber.isBlank() && iccid.isBlank()
        ) {
            return JSONObject()
        }
        return JSONObject().apply {
            put("imei", imei)
            put("phone_number", phoneNumber)
            put("carrier_name", carrierName)
            put("iccid", iccid)
        }
    }
}
