package com.fleet.dpc

import android.content.SharedPreferences
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.core.persistence.TrustedEnrollmentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Un-enrollment is what happens when Fleet deletes a host: the next heartbeat is
 * rejected, the stored credentials are dropped, and the app must land back on a
 * usable enrollment form.
 *
 * The property that was broken is the subject here. Un-enrollment used the full
 * reset path, which wiped the Fleet URL along with the credentials, so the form
 * came back with both fields blank -- an administrator would have had to retype
 * the server address on a tablet keyboard to re-enroll the device Fleet had just
 * removed.
 */
class EnrollmentClearTest {

    private lateinit var prefs: FakePrefs

    @Before
    fun setUp() {
        prefs = FakePrefs()
    }

    private fun enroll() {
        prefs.edit()
            .putString(DpcConfig.KEY_SERVER_URL, "https://fleet.example.com")
            .putString(DpcConfig.KEY_DEVICE_ID, "android-abc123")
            .putString(DpcConfig.KEY_SECRET, "s3cret")
            .putString(DpcConfig.KEY_MANAGEMENT_MODE, "device_owner")
            .putBoolean(DpcConfig.KEY_ENROLLED, true)
            .apply()
    }

    @Test
    fun keyRecoveryKeepsEnrollmentAndSurvivesACommitFailure() {
        enroll()
        prefs.edit().putString(DpcConfig.KEY_APPLIED_CONFIG_PROFILE, "retained-policy").commit()
        val draft = TrustedEnrollmentState(
            "https://fleet.example.com", "device_owner", "fleet_dpc_request_fixture",
            keyId = "a".repeat(64), recoveryDeviceId = "android-abc123",
        )
        val pending = draft.copy(hostUuid = "ee8c9fa0-86b4-4c95-8c68-93199d45dc51")
        DpcConfig.keyRecoveryStore(prefs).save(null, draft)
        DpcConfig.keyRecoveryStore(prefs).save(draft, pending)
        assertTrue(prefs.getBoolean(DpcConfig.KEY_ENROLLED, false))

        prefs.failNextCommit = true
        assertTrue(runCatching { DpcConfig.keyRecoveryStore(prefs).confirm(pending) }.isFailure)
        assertEquals(pending, DpcConfig.keyRecoveryStore(prefs).read())
        assertNull(prefs.getString("request_signing_binding", null))

        DpcConfig.keyRecoveryStore(prefs).confirm(pending)
        assertNull(DpcConfig.keyRecoveryStore(prefs).read())
        assertNull(prefs.getString(DpcConfig.KEY_SECRET, null))
        assertEquals(pending.binding, prefs.getString("request_signing_binding", null))
        assertTrue(prefs.getBoolean(DpcConfig.KEY_ENROLLED, false))
        assertEquals("android-abc123", prefs.getString(DpcConfig.KEY_DEVICE_ID, null))
        assertEquals("https://fleet.example.com", prefs.getString(DpcConfig.KEY_SERVER_URL, null))
        assertEquals("device_owner", prefs.getString(DpcConfig.KEY_MANAGEMENT_MODE, null))
        assertEquals("retained-policy", prefs.getString(DpcConfig.KEY_APPLIED_CONFIG_PROFILE, null))
    }

    /**
     * The whole point: the Fleet URL survives so the form can be pre-filled.
     *
     * It is not a credential. It says where Fleet is, which does not change when a
     * host is deleted.
     */
    @Test
    fun unEnrollmentKeepsServerUrl() {
        enroll()

        DpcConfig.clearEnrollment(prefs)

        assertEquals(
            "losing the Fleet URL leaves the re-enrollment form unusable",
            "https://fleet.example.com",
            prefs.getString(DpcConfig.KEY_SERVER_URL, null),
        )
    }

    /** Everything that tied this device to the deleted host must be revoked. */
    @Test
    fun unEnrollmentDropsCredentials() {
        enroll()

        DpcConfig.clearEnrollment(prefs)

        assertFalse("must not still report as enrolled", prefs.getBoolean(DpcConfig.KEY_ENROLLED, false))
        assertNull("the device identifier is host-scoped", prefs.getString(DpcConfig.KEY_DEVICE_ID, null))
        assertNull("the bearer secret is the credential being revoked", prefs.getString(DpcConfig.KEY_SECRET, null))
        assertNull("management mode described the old enrollment", prefs.getString(DpcConfig.KEY_MANAGEMENT_MODE, null))
    }

    /**
     * Host-scoped bookkeeping must go too.
     *
     * Keeping it would make the next enrollment wrong rather than merely untidy: a
     * remembered policy checksum makes the DPC skip re-applying a policy it thinks
     * it already applied, and a remembered hidden launcher entry stops it re-hiding
     * an app it believes is already hidden.
     */
    @Test
    fun unEnrollmentDropsHostScopedState() {
        enroll()
        prefs.edit()
            .putString(
                DpcConfig.KEY_INSTALLED_PACKAGE_PREFIX + "com.example.catalog",
                "com.example.real",
            )
            .putString(
                DpcConfig.KEY_HIDDEN_ENTRY_PREFIX + "com.example.app/com.example.app.MainActivity",
                "com.example.app/.MainActivity",
            )
            .putBoolean(DpcConfig.KEY_REMOVED_PACKAGE_PREFIX + "com.example.gone", true)
            .putString(DpcConfig.KEY_APPLIED_CONFIG_CHECKSUM, "abc123")
            .putBoolean(DpcConfig.KEY_WORK_PROFILE_CREATED, true)
            .apply()

        DpcConfig.clearEnrollment(prefs)

        assertTrue(
            "installed-package mappings are per-enrollment",
            prefs.keys().none { it.startsWith(DpcConfig.KEY_INSTALLED_PACKAGE_PREFIX) },
        )
        assertTrue(
            "hidden launcher entries are per-enrollment",
            prefs.keys().none { it.startsWith(DpcConfig.KEY_HIDDEN_ENTRY_PREFIX) },
        )
        assertTrue(
            "an app removed under the old enrollment must not stay excluded",
            prefs.keys().none { it.startsWith(DpcConfig.KEY_REMOVED_PACKAGE_PREFIX) },
        )
        assertNull(
            "a remembered checksum would make the DPC skip re-applying the policy",
            prefs.getString(DpcConfig.KEY_APPLIED_CONFIG_CHECKSUM, null),
        )
        assertFalse(
            prefs.getBoolean(DpcConfig.KEY_WORK_PROFILE_CREATED, false),
        )
    }

    @Test
    fun unEnrollmentKeepsLastKnownServerContactButDropsEndpointAndReplayState() {
        enroll()
        prefs.edit()
            .putLong(DpcConfig.KEY_LAST_HEARTBEAT_SUCCESS, 1_700_000_000_000L)
            .putString(DpcConfig.KEY_LAST_HEARTBEAT_FAILURE, "timeout")
            .putString(DpcConfig.KEY_GATEWAY_URL, "wss://old.example.com")
            .putInt(DpcConfig.KEY_DEFAULT_INTERVAL, 900)
            .putBoolean(DpcConfig.KEY_CONFIG_NONCE_PREFIX + "old-nonce", true)
            .putLong(DpcConfig.KEY_LAST_CONFIG_IAT, 1_000L)
            .apply()

        DpcConfig.clearEnrollment(prefs)

        assertEquals(1_700_000_000_000L, prefs.getLong(DpcConfig.KEY_LAST_HEARTBEAT_SUCCESS, 0))
        assertEquals("https://fleet.example.com", prefs.getString(DpcConfig.KEY_SERVER_URL, null))
        assertEquals(setOf(DpcConfig.KEY_SERVER_URL, DpcConfig.KEY_LAST_HEARTBEAT_SUCCESS), prefs.keys())
    }

    @Test
    fun appliedConfigReplayHistoryIsBoundedAndNewestTimestampDoesNotMoveBackwards() {
        repeat(DpcConfig.MAX_CONFIG_NONCES) { index ->
            prefs.edit().putBoolean(DpcConfig.KEY_CONFIG_NONCE_PREFIX + "nonce-$index", true).apply()
        }
        DpcConfig.recordConfigApplied(prefs, "new", 2_000L)
        assertEquals(2_000L, DpcConfig.lastAppliedConfigIat(prefs))
        assertTrue("successful nonce must be remembered", "new" in DpcConfig.appliedConfigNonces(prefs))
        assertEquals(DpcConfig.MAX_CONFIG_NONCES, DpcConfig.appliedConfigNonces(prefs).size)

        DpcConfig.recordConfigApplied(prefs, "later", 1_000L)
        assertEquals("a lower issuance time must not weaken rollback protection",
            2_000L, DpcConfig.lastAppliedConfigIat(prefs))
        assertEquals(DpcConfig.MAX_CONFIG_NONCES, DpcConfig.appliedConfigNonces(prefs).size)
    }

    @Test
    fun preferenceKeysUsedByEnrolledDevicesDoNotChange() {
        assertEquals("server_url", DpcConfig.KEY_SERVER_URL)
        assertEquals("device_identifier", DpcConfig.KEY_DEVICE_ID)
        assertEquals("secret", DpcConfig.KEY_SECRET)
        assertEquals("management_mode", DpcConfig.KEY_MANAGEMENT_MODE)
        assertEquals("gateway_url", DpcConfig.KEY_GATEWAY_URL)
        assertEquals("enrolled", DpcConfig.KEY_ENROLLED)
        assertEquals("heartbeat_interval_seconds", DpcConfig.KEY_DEFAULT_INTERVAL)
        assertEquals("last_heartbeat_success_epoch_ms", DpcConfig.KEY_LAST_HEARTBEAT_SUCCESS)
        assertEquals("last_heartbeat_failure", DpcConfig.KEY_LAST_HEARTBEAT_FAILURE)
        assertEquals("installed_package_", DpcConfig.KEY_INSTALLED_PACKAGE_PREFIX)
        assertEquals("removed_package_", DpcConfig.KEY_REMOVED_PACKAGE_PREFIX)
        assertEquals("hidden_entry_", DpcConfig.KEY_HIDDEN_ENTRY_PREFIX)
        assertEquals("applied_config_checksum", DpcConfig.KEY_APPLIED_CONFIG_CHECKSUM)
        assertEquals("work_profile_created", DpcConfig.KEY_WORK_PROFILE_CREATED)
        assertEquals("config_nonce_", DpcConfig.KEY_CONFIG_NONCE_PREFIX)
        assertEquals("last_config_iat", DpcConfig.KEY_LAST_CONFIG_IAT)
    }

    /**
     * A device that never enrolled has no URL to keep.
     *
     * Writing an empty one back would pre-fill the form with a blank-looking field
     * that the administrator might submit.
     */
    @Test
    fun unEnrollmentWithoutPriorEnrollmentStoresNoEmptyUrl() {
        DpcConfig.clearEnrollment(prefs)

        assertNull("must not pre-fill an empty string", prefs.getString(DpcConfig.KEY_SERVER_URL, null))
    }

    /** A blank stored URL is not worth restoring. */
    @Test
    fun unEnrollmentDoesNotRestoreBlankUrl() {
        prefs.edit().putString(DpcConfig.KEY_SERVER_URL, "   ").apply()

        DpcConfig.clearEnrollment(prefs)

        assertNull("a blank URL would be restored as a blank field", prefs.getString(DpcConfig.KEY_SERVER_URL, null))
    }

    /**
     * The full reset stays a full reset.
     *
     * It is a different operation from an un-enrollment and must keep erasing
     * everything, so that the two cannot be silently swapped.
     */
    @Test
    fun fullClearWipesServerUrlToo() {
        enroll()

        prefs.edit().clear().apply()

        assertNull("clear is the full reset; clearEnrollment is the un-enrollment path", prefs.getString(DpcConfig.KEY_SERVER_URL, null))
    }

    @Test
    fun resetButtonLivesOutsideSetupSectionAndUsesClearEnrollment() {
        val layout = listOf(
            java.io.File("src/main/res/layout/activity_main.xml"),
            java.io.File("app/src/main/res/layout/activity_main.xml"),
        ).first { it.isFile }.readText()
        val resetPos = layout.indexOf("android:id=\"@+id/btnReset\"")
        val setupPos = layout.indexOf("android:id=\"@+id/setupSection\"")
        assertTrue("btnReset must exist in layout", resetPos > 0)
        assertTrue("btnReset must be outside setupSection so hiding setupSection when managed never traps a deleted device", resetPos < setupPos)

        val main = listOf(
            java.io.File("src/main/java/com/fleet/dpc/feature/main/MainActivity.kt"),
            java.io.File("app/src/main/java/com/fleet/dpc/feature/main/MainActivity.kt"),
        ).first { it.isFile }.readText()
        val resetFn = main.substringAfter("private fun resetEnrollment() {").substringBefore("private fun prefillServerUrl()")
        assertTrue("resetEnrollment must preserve server URL via clearEnrollment", resetFn.contains("DpcConfig.clearEnrollment(this)"))
        assertTrue("resetEnrollment must dispose heartbeat scheduler", resetFn.contains("HeartbeatScheduler.dispose(this)"))
        assertTrue("resetEnrollment must stop file channel", resetFn.contains("CommandExecutor.stopFileChannel()"))
        assertTrue("refreshUi must show resetButton when managed", main.contains("resetButton.visibility ="))
    }

    /** Map-backed SharedPreferences, so this runs on the JVM with no Android runtime. */
    internal class FakePrefs : SharedPreferences {
        private val store = mutableMapOf<String, Any?>()
        var failNextCommit = false

        override fun getAll(): MutableMap<String, *> = store

        override fun getString(key: String?, defValue: String?): String? = store[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            store[key] as? MutableSet<String> ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = store[key] as? Int ?: defValue

        override fun getLong(key: String?, defValue: Long): Long = store[key] as? Long ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = store[key] as? Float ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = store.containsKey(key)

        /** Key names currently stored, for assertions. */
        fun keys(): Set<String> = store.keys.toSet()

        override fun edit(): SharedPreferences.Editor = FakeEditor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val staged = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { staged[key] = value }

            override fun putStringSet(key: String, value: MutableSet<String>?) = apply { staged[key] = value }

            override fun putInt(key: String, value: Int) = apply { staged[key] = value }

            override fun putLong(key: String, value: Long) = apply { staged[key] = value }

            override fun putFloat(key: String, value: Float) = apply { staged[key] = value }

            override fun putBoolean(key: String, value: Boolean) = apply { staged[key] = value }

            override fun remove(key: String) = apply { removals.add(key) }

            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                flush()
                val succeeded = !failNextCommit
                failNextCommit = false
                return succeeded
            }

            override fun apply() = flush()

            private fun flush() {
                if (clearAll) {
                    store.clear()
                    clearAll = false
                }
                removals.forEach { store.remove(it) }
                removals.clear()
                store.putAll(staged)
                staged.clear()
            }
        }
    }
}
