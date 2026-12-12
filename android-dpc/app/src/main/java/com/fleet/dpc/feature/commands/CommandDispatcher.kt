package com.fleet.dpc.feature.commands

import com.fleet.dpc.feature.configuration.ProfileApplicationException
import com.fleet.dpc.feature.configuration.ProfileVerificationPendingException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dispatches one received command batch.
 *
 * The facade supplies the extracted handlers and the legacy action boundary.
 */
internal class CommandDispatcher(
    private val handlers: Map<String, CommandHandler> = emptyMap(),
    private val applyProfile: ((JSONObject) -> JSONObject)? = null,
    private val kiosk: ((String, JSONObject) -> JSONObject)? = null,
    private val defer: ((String, JSONObject, String) -> Boolean)? = null,
    private val executeLegacy: (type: String, payload: JSONObject, uuid: String) -> Unit,
) {
    private val inventoryHandler: CommandHandler = InventoryCommandHandler()

    fun execute(commands: JSONArray): JSONObject {
        val results = JSONArray()
        for (i in 0 until commands.length()) {
            val cmd = commands.optJSONObject(i) ?: continue
            val uuid = cmd.optString("command_uuid")
            val type = cmd.optString("command_type")
            // Deliberately outside the catch: malformed serialized JSON aborts the batch.
            val payload = commandPayload(cmd)
            val result = JSONObject().apply { put("command_uuid", uuid) }
            try {
                if (defer?.invoke(type, payload, uuid) == true) continue
                if (type == "apply_profile" && applyProfile != null) {
                    result.put("policy_verification", applyProfile.invoke(payload))
                    result.put("error_code", "policy_verified")
                } else if (type == "set_kiosk_mode" && kiosk != null) {
                    result.put("kiosk_state", kiosk.invoke(uuid, payload))
                } else if (type == "inventory") inventoryHandler.execute(payload, uuid)
                else if (handlers.containsKey(type)) handlers.getValue(type).execute(payload, uuid)
                else executeLegacy(type, payload, uuid)
                result.put("status", "acknowledged")
            } catch (e: ProfileVerificationPendingException) {
                result.put("status","acknowledged")
                result.put("error_code","policy_verification_pending")
                result.put("error_message",e.message.orEmpty())
                result.put("policy_verification",e.result.json())
            } catch (e: Exception) {
                result.put("status", "error")
                result.put("error_code", (e as? com.fleet.dpc.feature.devicepolicy.KioskCommandTimingException)?.code
                    ?: (e as? com.fleet.dpc.feature.devicepolicy.KioskOperationException)?.code ?: e.javaClass.simpleName)
                result.put("error_message", e.message ?: "")
                if (e is ProfileApplicationException) result.put("policy_verification", e.result.json())
            }
            results.put(result)
        }
        return JSONObject().put("results", results)
    }

    companion object {
        fun commandPayload(command: JSONObject): JSONObject = when (val payload = command.opt("payload")) {
            is JSONObject -> payload
            is String -> if (payload.isBlank()) JSONObject() else JSONObject(payload)
            else -> JSONObject()
        }
    }
}

/** Handler contract for individually migrated commands; all other types use the legacy executor. */
internal fun interface CommandHandler {
    fun execute(payload: JSONObject, uuid: String)
}

/** Inventory is a no-op command: the next heartbeat supplies the actual inventory. */
private class InventoryCommandHandler : CommandHandler {
    override fun execute(payload: JSONObject, uuid: String) = Unit
}
