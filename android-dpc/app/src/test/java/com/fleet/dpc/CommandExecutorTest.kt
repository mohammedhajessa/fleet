package com.fleet.dpc

import android.app.PendingIntent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.UserManager
import com.fleet.dpc.feature.appmanagement.AppInstaller
import com.fleet.dpc.feature.commands.CommandExecutor
import com.fleet.dpc.feature.devicepolicy.appInstallRestrictions
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandExecutorTest {

    @Test
    fun packageInstallerCallbackIsMutableOnAndroid12AndLater() {
        val flags = AppInstaller.callbackFlags(Build.VERSION_CODES.S)

        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT, flags and PendingIntent.FLAG_UPDATE_CURRENT)
        assertEquals(PendingIntent.FLAG_MUTABLE, flags and PendingIntent.FLAG_MUTABLE)
    }

    @Test
    fun packageInstallerCallbackDoesNotUseUnsupportedMutableFlagBeforeAndroid12() {
        val flags = AppInstaller.callbackFlags(Build.VERSION_CODES.R)

        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT, flags)
    }

    @Test
    fun pendingUserActionIsNotAFinalInstallStatus() {
        assertFalse(AppInstaller.isFinalStatus(PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertTrue(AppInstaller.isFinalStatus(PackageInstaller.STATUS_SUCCESS))
        assertTrue(AppInstaller.isFinalStatus(PackageInstaller.STATUS_FAILURE))
    }

    @Test
    fun managedAppInstallationClearsOnlyTheProfileUnknownSourcesRestriction() {
        assertEquals(listOf(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES), appInstallRestrictions())
    }

    @Test
    fun readsObjectPayload() {
        val command = JSONObject()
            .put("payload", JSONObject().put("package_name", "com.example.app"))

        assertEquals("com.example.app", CommandExecutor.commandPayload(command).getString("package_name"))
    }

    @Test
    fun readsSerializedPayload() {
        val command = JSONObject()
            .put("payload", "{\"package_name\":\"com.example.app\"}")

        assertEquals("com.example.app", CommandExecutor.commandPayload(command).getString("package_name"))
    }

    @Test
    fun returnsEmptyPayloadWhenMissing() {
        assertFalse(CommandExecutor.commandPayload(JSONObject()).keys().hasNext())
    }

    @Test
    fun missingBlankAndNonObjectPayloadsKeepTheLegacyEmptyObjectFallback() {
        for (value in listOf(JSONObject.NULL, "", "   ", 42, true)) {
            val payload = CommandExecutor.commandPayload(JSONObject().put("payload", value))
            assertFalse("value=$value", payload.keys().hasNext())
        }
    }

    @Test
    fun serializedCommandPayloadPreservesNumbersBooleansAndExplicitNull() {
        val parsed = CommandExecutor.commandPayload(JSONObject().put("payload",
            """{"minimum":0,"enabled":false,"optional":null}"""))
        assertTrue(parsed.has("minimum"))
        assertEquals(0, parsed.getInt("minimum"))
        assertFalse(parsed.getBoolean("enabled"))
        assertTrue(parsed.isNull("optional"))
    }

    @Test
    fun malformedSerializedPayloadThrowsRatherThanSilentlyExecutingDefaults() {
        assertThrows(JSONException::class.java) {
            CommandExecutor.commandPayload(JSONObject().put("payload", "{not json"))
        }
    }
}
