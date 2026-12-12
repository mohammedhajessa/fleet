package com.fleet.dpc.feature.inventory

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OsInventoryCollectorTest {
    private class Source : OsInventorySource {
        val reads = mutableListOf<String>()
        var version: String? = "14"
        var sdk = 34
        var patch: String? = "2026-10-05"
        var failsAt: String? = null
        private fun <T> read(name: String, value: T): T {
            reads += name
            if (failsAt == name) throw SecurityException("Build read failed")
            return value
        }
        override fun release(): String? = read("release", version)
        override fun sdkInt(): Int = read("sdk", sdk)
        override fun securityPatch(): String? = read("patch", patch)
    }

    @Test fun exactThreeFieldsKeepJsonTypesAndSingleSequentialRead() {
        val source = Source()
        val json = JSONObject()
        OsInventoryCollector(source).appendVersionFields(json)
        assertEquals(setOf("android_version", "api_level", "security_patch_level"), json.keys().asSequence().toSet())
        assertEquals("14", json.getString("android_version"))
        assertEquals(34, json.getInt("api_level"))
        assertTrue(json.get("api_level") is Int)
        assertEquals("2026-10-05", json.getString("security_patch_level"))
        assertEquals(listOf("release", "sdk", "patch"), source.reads)
    }

    @Test fun nullableBuildFieldsOmitKeysAndEmptyStringsRemainStrings() {
        val source = Source().apply { version = null; sdk = 0; patch = null }
        val json = JSONObject().put("identity_boundary", "unchanged")
        OsInventoryCollector(source).appendVersionFields(json)
        assertEquals(setOf("identity_boundary", "api_level"), json.keys().asSequence().toSet())
        assertEquals(0, json.getInt("api_level"))
        source.version = ""
        source.patch = ""
        source.sdk = -1
        OsInventoryCollector(source).appendVersionFields(json)
        assertEquals("", json.getString("android_version"))
        assertEquals(-1, json.getInt("api_level"))
        assertEquals("", json.getString("security_patch_level"))
    }

    @Test fun doesNotReadAheadOrChangeExistingFields() {
        val source = Source()
        val collector = OsInventoryCollector(source)
        assertTrue(source.reads.isEmpty())
        source.version = "15"
        val parent = JSONObject().put("unrelated", 123)
        collector.appendVersionFields(parent)
        assertEquals("15", parent.getString("android_version"))
        assertEquals(123, parent.getInt("unrelated"))
        assertEquals(listOf("release", "sdk", "patch"), source.reads)
    }

    @Test fun eachGetterFailurePropagatesAndLaterReadsAreSkipped() {
        for ((field, expected) in listOf("release" to listOf("release"),
            "sdk" to listOf("release", "sdk"), "patch" to listOf("release", "sdk", "patch"))) {
            val source = Source().apply { failsAt = field }
            assertThrows(SecurityException::class.java) {
                OsInventoryCollector(source).appendVersionFields(JSONObject())
            }
            assertEquals(expected, source.reads)
        }
    }
}
