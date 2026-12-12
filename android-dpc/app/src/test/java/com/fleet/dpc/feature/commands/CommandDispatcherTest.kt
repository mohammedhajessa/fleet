package com.fleet.dpc.feature.commands

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs the production dispatch loop with a fake legacy device-action boundary; no Android owner is invoked. */
class CommandDispatcherTest {
    @Test fun kioskOperationFailureKeepsPreciseCodeAndNeverAcknowledges() {
        val dispatcher = CommandDispatcher(kiosk = { _, _ ->
            throw com.fleet.dpc.feature.devicepolicy.KioskOperationException("kiosk_permission_denied", "effective allowlist denied")
        }, executeLegacy = { _, _, _ -> error("unexpected legacy route") })
        val result = dispatcher.execute(JSONArray().put(command("one", "set_kiosk_mode", JSONObject())))
            .getJSONArray("results").getJSONObject(0)
        assertEquals("error", result.getString("status"))
        assertEquals("kiosk_permission_denied", result.getString("error_code"))
        assertTrue(result.getString("error_message").contains("effective allowlist denied"))
        assertFalse(result.has("kiosk_state"))
    }

    private fun command(uuid: String, type: String, payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    @Test
    fun routesInventoryWithoutCallingLegacyAndPreservesArrayOrderAndDuplicates() {
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { type, payload, uuid ->
            calls.add("$uuid:$type:${payload.optInt("value")}")
        }
        val results = dispatcher.execute(JSONArray()
            .put("not an object")
            .put(command("a", "lock", JSONObject().put("value", 1)))
            .put(command("b", "inventory"))
            .put(command("a", "lock", "{\"value\":2}"))
            .put(command("b", "inventory"))).getJSONArray("results")

        assertEquals(listOf("a:lock:1", "a:lock:2"), calls)
        assertEquals(4, results.length())
        assertEquals(listOf("a", "b", "a", "b"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        for (i in 0 until results.length()) {
            val result = results.getJSONObject(i)
            assertEquals("acknowledged", result.getString("status"))
            assertFalse(result.has("error_code"))
            assertFalse(result.has("error_message"))
        }
    }

    @Test
    fun unknownAndFailedCommandsKeepLegacyErrorEnvelopeAndContinueInOrder() {
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { type, _, uuid ->
            calls.add(uuid)
            if (type == "unknown") error("unsupported command type: $type")
            if (type == "failed") throw IllegalArgumentException("bad input")
        }
        val results = dispatcher.execute(JSONArray()
            .put(command("one", "unknown"))
            .put(command("two", "failed"))
            .put(command("three", "inventory"))
            .put(command("four", "lock"))).getJSONArray("results")

        assertEquals(listOf("one", "two", "four"), calls)
        assertEquals(4, results.length())
        assertEquals("error", results.getJSONObject(0).getString("status"))
        assertEquals("IllegalStateException", results.getJSONObject(0).getString("error_code"))
        assertEquals("unsupported command type: unknown", results.getJSONObject(0).getString("error_message"))
        assertEquals("error", results.getJSONObject(1).getString("status"))
        assertEquals("IllegalArgumentException", results.getJSONObject(1).getString("error_code"))
        assertEquals("bad input", results.getJSONObject(1).getString("error_message"))
        assertEquals("acknowledged", results.getJSONObject(2).getString("status"))
        assertEquals("acknowledged", results.getJSONObject(3).getString("status"))
    }

    @Test
    fun malformedSerializedPayloadAbortsBatchBeforeLaterCommandsRun() {
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { _, _, uuid -> calls.add(uuid) }
        assertThrows(JSONException::class.java) {
            dispatcher.execute(JSONArray().put(command("first", "lock"))
                .put(command("bad", "inventory", "{invalid"))
                .put(command("last", "lock")))
        }
        assertEquals(listOf("first"), calls)
    }

    @Test
    fun slowCommandHasNoDispatcherDeadlineAndBlocksFollowingCommands() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = mutableListOf<String>()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit<JSONObject> {
                CommandDispatcher { _, _, uuid ->
                    if (uuid == "slow") {
                        entered.countDown()
                        release.await()
                    }
                    calls.add(uuid)
                }.execute(JSONArray().put(command("slow", "lock")).put(command("next", "lock")))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { future.get(100, TimeUnit.MILLISECONDS) }
            assertTrue(calls.isEmpty())
            release.countDown()
            val results = future.get(5, TimeUnit.SECONDS).getJSONArray("results")
            assertEquals(2, results.length())
            assertEquals(listOf("slow", "next"), calls)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun interruptedHandlerProducesErrorAndBatchContinuesWhenCallerInterruptsThread() {
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val output = AtomicReference<JSONObject>()
        val calls = mutableListOf<String>()
        val thread = Thread {
            try {
                output.set(CommandDispatcher { _, _, uuid ->
                    if (uuid == "waiting") {
                        entered.countDown()
                        CountDownLatch(1).await()
                    }
                    calls.add(uuid)
                }.execute(JSONArray().put(command("waiting", "lock"))
                    .put(command("after", "inventory"))
                    .put(command("last", "lock"))))
            } finally {
                finished.countDown()
            }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            thread.interrupt()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            val results = output.get().getJSONArray("results")
            assertEquals("error", results.getJSONObject(0).getString("status"))
            assertEquals("InterruptedException", results.getJSONObject(0).getString("error_code"))
            assertEquals("acknowledged", results.getJSONObject(1).getString("status"))
            assertEquals("acknowledged", results.getJSONObject(2).getString("status"))
            assertEquals(listOf("last"), calls)
        } finally {
            thread.interrupt()
        }
    }

    @Test
    fun redeliveredBatchReexecutesCommandsAndLeavesSessionCommandsOnLegacyPath() {
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { type, _, uuid ->
            calls.add("$uuid:$type")
        }
        val batch = JSONArray().put(command("same", "lock"))
            .put(command("screen", "stop_remote_session"))
            .put(command("screen-start", "start_remote_session"))
        repeat(2) {
            val results = dispatcher.execute(batch).getJSONArray("results")
            assertEquals(3, results.length())
            assertEquals("acknowledged", results.getJSONObject(0).getString("status"))
        }
        assertEquals(listOf("same:lock", "screen:stop_remote_session", "screen-start:start_remote_session",
            "same:lock", "screen:stop_remote_session", "screen-start:start_remote_session"), calls)
    }

    @Test
    fun inventoryDoesNotInvokeTheLegacyBoundaryThatOwnsSessions() {
        val legacyCalls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { type, _, _ -> legacyCalls.add(type) }
        val results = dispatcher.execute(JSONArray().put(command("inventory-1", "inventory")))
            .getJSONArray("results")
        assertEquals("acknowledged", results.getJSONObject(0).getString("status"))
        assertTrue(legacyCalls.isEmpty())
        // Actual FileSessionManager/RemoteSessionManager lifecycle still needs Android tests.
    }

    @Test
    fun absentNullNonObjectAndBlankPayloadsReachLegacyAsEmptyObjects() {
        val seen = mutableListOf<Pair<String, String>>()
        val dispatcher = CommandDispatcher { _, payload, uuid ->
            seen.add(uuid to payload.toString())
        }
        val results = dispatcher.execute(JSONArray()
            .put(command("absent", "legacy"))
            .put(command("null", "legacy", JSONObject.NULL))
            .put(command("number", "legacy", 42))
            .put(command("array", "legacy", JSONArray().put(1)))
            .put(command("blank", "legacy", " \t "))).getJSONArray("results")

        assertEquals(listOf("absent", "null", "number", "array", "blank").map { it to "{}" }, seen)
        assertEquals(5, results.length())
        for (i in 0 until results.length()) {
            assertEquals("acknowledged", results.getJSONObject(i).getString("status"))
        }
    }

    @Test
    fun missingIdentifiersAndNullExceptionMessageRetainExistingResultEnvelope() {
        val calls = mutableListOf<Pair<String, String>>()
        val dispatcher = CommandDispatcher { type, _, uuid ->
            calls.add(type to uuid)
            throw IllegalArgumentException()
        }
        val results = dispatcher.execute(JSONArray().put(JSONObject()).put(command("known", "inventory")))
            .getJSONArray("results")

        assertEquals(listOf("" to ""), calls)
        assertEquals(2, results.length())
        assertEquals("", results.getJSONObject(0).getString("command_uuid"))
        assertEquals("error", results.getJSONObject(0).getString("status"))
        assertEquals("IllegalArgumentException", results.getJSONObject(0).getString("error_code"))
        assertEquals("", results.getJSONObject(0).getString("error_message"))
        assertEquals("acknowledged", results.getJSONObject(1).getString("status"))
    }
}
