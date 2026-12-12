package com.fleet.dpc

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source contract only; install-over-existing-data and Keystore access need device tests. */
class PersistedIdentityContractTest {
    private fun source(file: String): String {
        val owner = when (file) {
            "MainActivity" -> "main"
            "ProvisioningModeActivity" -> "enrollment"
            "FleetDeviceAdminReceiver", "PasswordToken" -> "devicepolicy"
            else -> error("unexpected identity source $file")
        }
        return listOf(
            File("src/main/java/com/fleet/dpc/feature/$owner/$file.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/$owner/$file.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("missing source $file")
    }

    @Test
    fun resetTokenKeepsAliasSecureStoreAndExistingPreferenceNames() {
        val token = source("PasswordToken")
        for (name in listOf("AndroidKeyStore", "fleet_dpc_reset_password_token", "fleet_dpc_secure",
            "reset_password_token_ciphertext", "reset_password_token_iv", "reset_password_token_provisioned",
            "passcode_set_by_fleet", "reset_token_rearm_attempted", "reset_token_rearm_error",
            "reset_token_set_at", "AES/GCM/NoPadding")) {
            assertTrue("lost persistent token identifier: $name", token.contains("= \"$name\""))
        }
    }

    @Test
    fun diskIndexKeepsItsFilenameVersionAndTableNames() {
        val index = listOf(
            File("src/main/java/com/fleet/dpc/feature/filemanagement/DirectoryIndex.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/filemanagement/DirectoryIndex.kt"),
        ).first { it.isFile }.readText()
        assertTrue(index.contains("SQLiteOpenHelper(context, \"fleet-file-index.db\", null, 1)"))
        assertTrue(index.contains("CREATE TABLE directory_meta ("))
        assertTrue(index.contains("CREATE TABLE file_entry ("))
        assertTrue(index.contains("PRIMARY KEY (directory, snapshot, path)"))
    }

    @Test
    fun provisioningAndLinksKeepTheirExternalInputs() {
        val receiver = source("FleetDeviceAdminReceiver")
        val main = source("MainActivity")
        val mode = source("ProvisioningModeActivity")
        assertTrue(receiver.contains("extras.getString(\"fleet_server_url\")"))
        assertTrue(receiver.contains("extras.getString(\"enroll_token\")"))
        assertTrue(mode.contains("provisioningExtras()?.getString(\"management_mode\")"))
        for (name in listOf("fleet_server_url", "enroll_token", "management_mode")) {
            assertTrue("missing provisioning extra: $name", main.contains("putString(\"$name\","))
        }
        for (name in listOf("server_url", "enroll_token", "management_mode")) {
            assertTrue("missing enrollment URI field: $name", main.contains("getQueryParameter(\"$name\")"))
        }
        assertTrue(main.contains("data.scheme != \"fleetdpc\""))
        assertTrue(main.contains("data.host != \"config\""))
        assertTrue(main.contains("data.path?.trimEnd('/') != \"/update\""))
        assertTrue(main.contains("getQueryParameter(\"payload\")"))
        assertTrue(main.contains("getQueryParameter(\"sig\")"))
    }
}
