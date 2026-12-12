package com.fleet.dpc.feature.filemanagement

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QueuedFileRequestBatchTest {
    @Test fun skipsNonObjectsAndBlankIdsButKeepsDuplicateIdsInOrder() {
        val requests = JSONArray().put(false).put(JSONObject().put("op", "skip"))
            .put(JSONObject().put("request_uuid", "").put("op", "skip"))
            .put(JSONObject().put("request_uuid", "same").put("op", "files.roots"))
            .put(JSONObject().put("request_uuid", "same").put("op", "files.list")
                .put("params", JSONObject().put("path", "a")))
        val calls = mutableListOf<String>()
        val results = QueuedFileRequestBatch.execute(requests) { op, params ->
            calls.add("$op:${params.optString("path")}")
            JSONObject().put("ok", true).put("response", JSONObject().put("count", calls.size))
        }
        assertEquals(listOf("files.roots:", "files.list:a"), calls)
        assertEquals(2, results.length())
        assertEquals("same", results.getJSONObject(0).getString("request_uuid"))
        assertEquals("same", results.getJSONObject(1).getString("request_uuid"))
        assertEquals(2, results.getJSONObject(1).getJSONObject("response").getInt("count"))
    }

    @Test fun absentAndNonObjectFieldsKeepLegacyDefaultsAndErrorEnvelope() {
        val input = JSONArray().put(JSONObject().put("request_uuid", "error").put("params", "bad"))
        val results = QueuedFileRequestBatch.execute(input) { op, params ->
            assertEquals("", op)
            assertEquals(0, params.length())
            JSONObject().put("ok", false).put("error_message", "failed")
        }
        val result = results.getJSONObject(0)
        assertEquals(setOf("request_uuid", "ok", "response", "error_message"), result.keys().asSequence().toSet())
        assertFalse(result.getBoolean("ok"))
        assertEquals(JSONObject.NULL, result.get("response"))
        assertEquals("failed", result.getString("error_message"))
    }

    @Test fun doesNotSwallowUnexpectedExceptionsOrRunEmptyBatch() {
        assertEquals(0, QueuedFileRequestBatch.execute(JSONArray()) { _, _ -> error("called") }.length())
        val requests = JSONArray().put(JSONObject().put("request_uuid", "x"))
        assertThrows(IllegalStateException::class.java) {
            QueuedFileRequestBatch.execute(requests) { _, _ -> error("broken") }
        }
    }
}
