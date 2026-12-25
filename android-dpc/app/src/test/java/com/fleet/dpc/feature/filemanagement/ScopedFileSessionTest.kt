package com.fleet.dpc.feature.filemanagement

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopedFileSessionTest {

    @Test
    fun `file device path matches backend and gateway contract`() {
        assertEquals("/remote/ws/files/device", FileSessionManager.FILE_DEVICE_PATH)
        assertTrue(
            "scoped reconnect limit must be bounded",
            FileSessionManager.MAX_SCOPED_RECONNECT_ATTEMPTS in 1..10,
        )
    }

    @Test
    fun `live response envelope preserves request id, type, and ok flag`() {
        val okPayload = JSONObject().put("roots", org.json.JSONArray())
        val okMsg = FileLiveResponse.success("req-42", "files.roots.result", okPayload)
        assertEquals("files.roots.result", okMsg.getString("type"))
        assertEquals("req-42", okMsg.getString("request_id"))
        assertTrue(okMsg.getBoolean("ok"))

        val errMsg = FileLiveResponse.error("req-43", "permission denied")
        assertEquals("files.error", errMsg.getString("type"))
        assertEquals("req-43", errMsg.getString("request_id"))
        assertFalse(errMsg.getBoolean("ok"))
        assertEquals("permission denied", errMsg.getString("error_message"))
    }
}
