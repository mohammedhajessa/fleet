package com.fleet.dpc.feature.filemanagement

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FileLiveResponseTest {
    @Test fun successFlattensPayloadWithoutChangingItsLegacyOverwriteOrder() {
        val payload = JSONObject().put("entries", 2).put("path", "/files")
        val result = FileLiveResponse.success("req", "files.list.result", payload)
        assertEquals(setOf("type", "request_id", "ok", "entries", "path"), result.keys().asSequence().toSet())
        assertEquals("files.list.result", result.getString("type"))
        assertEquals("req", result.getString("request_id"))
        assertTrue(result.getBoolean("ok"))
        assertEquals(2, result.getInt("entries"))
        // Existing merge lets a payload override an envelope key; do not change the wire behavior here.
        assertFalse(FileLiveResponse.success("req", "files.list.result",
            JSONObject().put("ok", false)).getBoolean("ok"))
        assertEquals(2, payload.length()) // the helper must not mutate its payload
    }

    @Test fun errorPreservesTheLiveChannelErrorShape() {
        val result = FileLiveResponse.error("req", "denied")
        assertEquals(setOf("type", "request_id", "ok", "error"), result.keys().asSequence().toSet())
        assertEquals("files.error", result.getString("type"))
        assertEquals("req", result.getString("request_id"))
        assertFalse(result.getBoolean("ok"))
        assertEquals("denied", result.getString("error"))
    }
}
