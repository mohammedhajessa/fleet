package com.fleet.dpc

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.fleet.dpc.core.persistence.DpcConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reporting cadence, and whether the server is actually allowed to set it.
 *
 * These assertions are about a bug that was invisible in normal operation: the
 * clamp read `coerceIn(10, 15)`, so every value Fleet sent above fifteen was
 * quietly discarded. Nothing failed, no log line appeared, and a device asking
 * once every fifteen minutes was asked once every fifteen seconds instead. The
 * only way to catch that is to state the intended range.
 */
class HeartbeatIntervalTest {

    private val prefs = FakePrefs()

    private fun context(): Context = object : ContextWrapper(null) {
        // DpcConfig reads through applicationContext, so the double has to answer
        // that with itself or the helper dereferences the null base.
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getPackageName(): String = "com.fleet.dpc"
    }

    @Test
    fun `defaults to fifteen seconds before the server has said otherwise`() {
        assertEquals(15, DpcConfig.heartbeatIntervalSeconds(context()))
    }

    @Test
    fun `honours a longer interval chosen by the server`() {
        prefs.edit().putInt(DpcConfig.KEY_DEFAULT_INTERVAL, 900).commit()
        assertEquals(900, DpcConfig.heartbeatIntervalSeconds(context()))
    }

    @Test
    fun `accepts the fast tick Fleet asks for while file work is waiting`() {
        // Fleet's PendingWorkHeartbeatIntervalSeconds. The two values are a pair: if
        // the floor here ever climbs above it, Fleet's request gets rounded up and
        // the fast cadence silently never happens -- the same class of bug as the
        // old `coerceIn(10, 15)`, arriving from the other side.
        prefs.edit().putInt(DpcConfig.KEY_DEFAULT_INTERVAL, 5).commit()
        assertEquals(5, DpcConfig.heartbeatIntervalSeconds(context()))
    }

    @Test
    fun `an absurd interval from the server is still bounded`() {
        prefs.edit().putInt(DpcConfig.KEY_DEFAULT_INTERVAL, 100_000).commit()
        assertTrue(
            "a server value must not be able to park the device for a day",
            DpcConfig.heartbeatIntervalSeconds(context()) <= 900,
        )
        prefs.edit().putInt(DpcConfig.KEY_DEFAULT_INTERVAL, 0).commit()
        assertTrue(
            "nor starve it entirely",
            DpcConfig.heartbeatIntervalSeconds(context()) >= DpcConfig.MIN_SERVER_HEARTBEAT_INTERVAL_SECONDS,
        )
    }

    /** Minimal in-memory [SharedPreferences], enough for the config helpers. */
    private class FakePrefs : SharedPreferences {
        private val store = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = store
        override fun getString(key: String, defValue: String?): String? = store[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            store[key] as? MutableSet<String> ?: defValues

        override fun getInt(key: String, defValue: Int): Int = store[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = store[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = store[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = store.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            override fun putString(key: String, value: String?) = apply { store[key] = value }

            override fun putStringSet(key: String, value: MutableSet<String>?) = apply { store[key] = value }
            override fun putInt(key: String, value: Int) = apply { store[key] = value }
            override fun putLong(key: String, value: Long) = apply { store[key] = value }
            override fun putFloat(key: String, value: Float) = apply { store[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { store[key] = value }
            override fun remove(key: String) = apply { store.remove(key) }
            override fun clear() = apply { store.clear() }
            override fun commit(): Boolean = true
            override fun apply() = Unit
        }
    }
}
