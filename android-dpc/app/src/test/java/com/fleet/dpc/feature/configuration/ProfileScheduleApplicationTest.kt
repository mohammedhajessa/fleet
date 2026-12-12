package com.fleet.dpc.feature.configuration

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfileScheduleApplicationTest {
    private fun state(text: String) = ProfileSchedulePlan.State(ProfileSchedulePlan.hash(text),text)

    @Test fun savesAdmissionBeforeSettersAndOnlyCompletesAfterReadBack() {
        val saved = JSONObject(); val writes = mutableListOf<JSONObject>()
        assertTrue(ProfileScheduleApplication.applyOnce(saved,state(""),
            persist={writes.add(JSONObject(it.toString()))},apply={
                assertEquals("applying",writes.last().getString("application_phase"))
                assertEquals(1,writes.size)
            }))
        assertEquals("applied",writes.last().getString("application_phase"))
        assertFalse(ProfileScheduleApplication.applyOnce(saved,state(""),persist={fail("duplicate persisted")},apply={fail("duplicate setter")}))
    }

    @Test fun failedStateDoesNotRetryOnEveryTickOrProcessRestart() {
        var saved = JSONObject(); var calls = 0
        val target = state("{}"); var stored = ""
        val persist: (JSONObject) -> Unit = {stored=it.toString()}
        assertTrue(ProfileScheduleApplication.applyOnce(saved,target,persist){calls++;throw IllegalStateException("private failure detail")})
        repeat(50) {
            saved = JSONObject(stored)
            assertFalse(ProfileScheduleApplication.applyOnce(saved,target,persist){calls++})
        }
        assertEquals(1,calls)
        assertEquals("failed",saved.getString("application_phase"))
        assertEquals("IllegalStateException",saved.getString("error"))
        assertFalse(saved.toString().contains("private failure detail"))
    }

    @Test fun interruptedSetterIsRecoveredInsteadOfBeingMistakenForACompletedFailure() {
        val target = state("{}"); var stored = ""
        // A VM/process crash is not a caught policy failure.
        assertThrows(AssertionError::class.java) {
            ProfileScheduleApplication.applyOnce(JSONObject(),target,persist={stored=it.toString()}) {throw AssertionError("process died")}
        }
        assertEquals("applying",JSONObject(stored).getString("application_phase"))
        var repaired = false
        assertTrue(ProfileScheduleApplication.applyOnce(JSONObject(stored),target,persist={stored=it.toString()}) {repaired=true})
        assertTrue(repaired)
        assertEquals("applied",JSONObject(stored).getString("application_phase"))
    }

    @Test fun aNewStateCanRunAfterFailureAndANewRevisionHasItsOwnJournal() {
        val saved = JSONObject(); var calls=0
        ProfileScheduleApplication.applyOnce(saved,state(""),persist={}){throw IllegalArgumentException()}
        assertTrue(ProfileScheduleApplication.applyOnce(saved,state("{}"),persist={}){calls++})
        assertTrue(ProfileScheduleApplication.applyOnce(JSONObject(),state("{}"),persist={}){calls++})
        assertEquals(2,calls)
    }

    @Test fun persistenceFailureBeforeAdmissionNeverReachesAndroidSetters() {
        assertThrows(IllegalStateException::class.java) {
            ProfileScheduleApplication.applyOnce(JSONObject(),state(""),persist={throw IllegalStateException("disk full")}){fail("setter without durable admission")}
        }
    }
}
