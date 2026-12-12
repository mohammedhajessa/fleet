package com.fleet.dpc.feature.main

import com.fleet.dpc.feature.main.CatalogPresentation.AppStatus
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the real extracted presentation code, without an Android Activity. */
class CatalogPresentationTest {
    @Test fun groupingRetainsSectionOrderAndSkipsMalformedEntriesWithoutClassifyingThem() {
        val apps = JSONArray()
            .put(JSONObject().put("id", "install-1"))
            .put("invalid")
            .put(JSONObject().put("id", "update-1"))
            .put(JSONObject().put("id", "installed-1"))
            .put(JSONObject().put("id", "update-2"))
        val classified = mutableListOf<String>()
        val grouped = CatalogPresentation.group(apps) { app ->
            val id = app.getString("id")
            classified.add(id)
            when {
                id.startsWith("update") -> AppStatus.UPDATE
                id.startsWith("install-") -> AppStatus.INSTALL
                else -> AppStatus.INSTALLED
            }
        }
        assertEquals(listOf("install-1", "update-1", "installed-1", "update-2"), classified)
        assertEquals(listOf("update-1", "update-2"), grouped.updates.map { it.getString("id") })
        assertEquals(listOf("install-1"), grouped.notInstalled.map { it.getString("id") })
        assertEquals(listOf("installed-1"), grouped.installed.map { it.getString("id") })
    }

    @Test fun emptyAndNonObjectCatalogsDoNotCallClassifier() {
        for (apps in listOf(JSONArray(), JSONArray().put(1).put(JSONObject.NULL))) {
            val grouped = CatalogPresentation.group(apps) { error("unexpected classification") }
            assertTrue(grouped.updates.isEmpty())
            assertTrue(grouped.notInstalled.isEmpty())
            assertTrue(grouped.installed.isEmpty())
        }
    }

    @Test fun searchNormalizationAndKeyKeepLocaleAndMissingFieldSemantics() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("istanbul", CatalogPresentation.normalizeQuery("  ISTANBUL  "))
            assertEquals("", CatalogPresentation.normalizeQuery(null))
            assertEquals("istanbul example.app", CatalogPresentation.searchKey(
                JSONObject().put("app_name", "Istanbul").put("package_name", "EXAMPLE.App")))
            assertEquals(" ", CatalogPresentation.searchKey(JSONObject()))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun searchMatchingRetainsCaseSensitiveContainsAndEmptyQuery() {
        assertTrue(CatalogPresentation.matches("", "anything"))
        assertTrue(CatalogPresentation.matches("app", "example.app"))
        assertFalse(CatalogPresentation.matches("App", "example.app"))
        assertFalse(CatalogPresentation.matches("missing", "example.app"))
    }

    @Test fun binarySizeLabelsKeepOriginalThresholdsAndRounding() {
        assertEquals("-1 B", CatalogPresentation.formatSize(-1))
        assertEquals("1023 B", CatalogPresentation.formatSize(1023))
        assertEquals("1 KB", CatalogPresentation.formatSize(1024))
        assertEquals("1024 KB", CatalogPresentation.formatSize(1024L * 1024L - 1))
        assertEquals("1.0 MB", CatalogPresentation.formatSize(1024L * 1024L))
        assertEquals("1.5 MB", CatalogPresentation.formatSize(1536L * 1024L))
    }

    @Test fun installedVersionDecisionUsesRealCodeThenFallsBackToDisplayCode() {
        val app = JSONObject().put("real_version_code", "200").put("version_code", "300")
        assertEquals(AppStatus.UPDATE, CatalogPresentation.statusForInstalledVersion(app, 199))
        assertEquals(AppStatus.INSTALLED, CatalogPresentation.statusForInstalledVersion(app, 200))
        assertEquals(AppStatus.INSTALLED, CatalogPresentation.statusForInstalledVersion(app, 250))
        app.put("real_version_code", "")
        assertEquals(AppStatus.UPDATE, CatalogPresentation.statusForInstalledVersion(app, 250))
        app.put("real_version_code", "not-a-number")
        assertEquals(AppStatus.UPDATE, CatalogPresentation.statusForInstalledVersion(app, 250))
    }

    @Test fun absentOverflowAndNegativeVersionValuesRetainTheirLegacyFallback() {
        val app = JSONObject()
        assertEquals(AppStatus.INSTALLED, CatalogPresentation.statusForInstalledVersion(app, 0))
        app.put("real_version_code", "9223372036854775808").put("version_code", "-1")
        assertEquals(AppStatus.UPDATE, CatalogPresentation.statusForInstalledVersion(app, -2))
        assertEquals(AppStatus.INSTALLED, CatalogPresentation.statusForInstalledVersion(app, -1))
    }
}
