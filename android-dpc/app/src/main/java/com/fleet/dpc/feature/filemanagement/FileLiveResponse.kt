package com.fleet.dpc.feature.filemanagement

import org.json.JSONObject

/** Existing live file-channel envelopes; socket writes stay in FileSessionManager. */
internal object FileLiveResponse {
    fun success(requestId: String, type: String, payload: JSONObject): JSONObject =
        JSONObject().put("type", type)
            .put("request_id", requestId)
            .put("ok", true)
            .let { envelope ->
                payload.keys().forEach { key -> envelope.put(key, payload.get(key)) }
                envelope
            }

    fun error(requestId: String, message: String): JSONObject =
        JSONObject().put("type", "files.error").put("request_id", requestId)
            .put("ok", false).put("error", message)
}
