package com.fleet.dpc.feature.filemanagement

import org.json.JSONArray
import org.json.JSONObject

/** Convert a heartbeat's queued file requests to result envelopes, in input order. */
internal object QueuedFileRequestBatch {
    fun execute(requests: JSONArray, answer: (String, JSONObject) -> JSONObject): JSONArray {
        val results = JSONArray()
        for (i in 0 until requests.length()) {
            val request = requests.optJSONObject(i) ?: continue
            val uuid = request.optString("request_uuid")
            if (uuid.isEmpty()) continue
            val response = answer(request.optString("op"), request.optJSONObject("params") ?: JSONObject())
            results.put(JSONObject()
                .put("request_uuid", uuid)
                .put("ok", response.optBoolean("ok"))
                .put("response", response.optJSONObject("response") ?: JSONObject.NULL)
                .put("error_message", response.optString("error_message")))
        }
        return results
    }
}
