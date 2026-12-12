package com.fleet.dpc.feature.main

import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins catalog presentation before extraction. Source guards cannot replace Android UI testing. */
class MainCatalogCharacterizationTest {
    private fun activity() = listOf(
        File("src/main/java/com/fleet/dpc/feature/main/MainActivity.kt"),
        File("app/src/main/java/com/fleet/dpc/feature/main/MainActivity.kt"),
    ).first { it.isFile }.readText()
    private fun presentation() = listOf(
        File("src/main/java/com/fleet/dpc/feature/main/CatalogPresentation.kt"),
        File("app/src/main/java/com/fleet/dpc/feature/main/CatalogPresentation.kt"),
    ).first { it.isFile }.readText()

    @Test fun sectionGroupingSkipsNonObjectsAndKeepsInputOrderWithinEachGroup() {
        val data = JSONArray().put(JSONObject().put("package_name", "update-a"))
            .put("not an app").put(JSONObject().put("package_name", "install-a"))
            .put(JSONObject().put("package_name", "update-b"))
        val update = mutableListOf<String>()
        val install = mutableListOf<String>()
        for (index in 0 until data.length()) {
            val app = data.optJSONObject(index) ?: continue
            val name = app.optString("package_name")
            if (name.startsWith("update")) update.add(name) else install.add(name)
        }
        assertEquals(listOf("update-a", "update-b"), update)
        assertEquals(listOf("install-a"), install)
        val source = activity()
        val body = source.substringAfter("private fun renderCatalog(apps: JSONArray) {")
            .substringBefore("private fun addSection(")
        val markers = listOf("catalogContainer.removeAllViews()", "sections.clear()",
            "val groups = CatalogPresentation.group(apps, ::statusOf)",
            "addSection(R.string.section_updates, groups.updates)",
            "addSection(R.string.section_not_installed, groups.notInstalled)",
            "addSection(R.string.section_installed, groups.installed)",
            "if (apps.length() == 0)", "emptyCatalog.setText(R.string.no_apps)", "applySearch()")
        var previous = -1
        for (marker in markers) {
            val position = body.indexOf(marker)
            assertTrue("missing/reordered: $marker", position > previous)
            previous = position
        }
        val moved = presentation()
        for (marker in listOf("val updates = mutableListOf<JSONObject>()", "val notInstalled = mutableListOf<JSONObject>()",
            "val installed = mutableListOf<JSONObject>()", "apps.optJSONObject(index) ?: continue",
            "when (statusOf(app))", "AppStatus.UPDATE -> updates.add(app)",
            "AppStatus.INSTALL -> notInstalled.add(app)", "AppStatus.INSTALLED -> installed.add(app)")) {
            assertTrue("missing from presentation: $marker", moved.contains(marker))
        }
    }

    @Test fun searchKeysUseRawNameAndPackageWithUsLocaleAndTrimmedQuery() {
        val app = JSONObject().put("app_name", "Istanbul").put("package_name", "EXAMPLE.App")
        assertEquals("istanbul example.app",
            "${app.optString("app_name")} ${app.optString("package_name")}".lowercase(Locale.US))
        assertEquals("app", "  APP  ".trim().lowercase(Locale.US))
        val source = activity()
        assertTrue(source.contains("searchQuery = CatalogPresentation.normalizeQuery(s)"))
        assertTrue(presentation().contains("text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()"))
        assertTrue(presentation().contains("return \"\$name \$packageName\".lowercase(Locale.US)"))
        val body = source.substringAfter("private fun applySearch() {").substringBefore("private fun statusOf(")
        for (marker in listOf("if (sections.isEmpty()) return", "CatalogPresentation.matches(searchQuery, card.search)",
            "card.root.visibility = if (visible) View.VISIBLE else View.GONE",
            "section.root.visibility = if (sectionVisible) View.VISIBLE else View.GONE",
            "searchQuery.isNotEmpty() -> {", "emptyCatalog.setText(R.string.no_apps_match)")) {
            assertTrue("missing: $marker", body.contains(marker))
        }
        assertTrue(presentation().contains("query.isEmpty() || key.contains(query)"))
    }

    @Test fun displayedSizeRetainsBinaryThresholdsUsLocaleAndOneDecimalMegabytes() {
        fun legacy(bytes: Long): String = when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
        assertEquals("1023 B", legacy(1023))
        assertEquals("1 KB", legacy(1024))
        assertEquals("1.5 MB", legacy(1572864))
        assertEquals("-1 B", legacy(-1))
        val src = presentation()
        assertTrue(src.contains("String.format(Locale.US, \"%.1f MB\", bytes / (1024.0 * 1024.0))"))
        assertTrue(src.contains("String.format(Locale.US, \"%.0f KB\", bytes / 1024.0)"))
        assertTrue(activity().contains("CatalogPresentation.formatSize(app.optLong(\"size_bytes\"))"))
    }

    @Test fun lifecyclePermissionsAndSensitiveActionsStayWithActivity() {
        val src = activity()
        val startup = src.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {")
            .substringBefore("override fun onNewIntent(")
        var previous = -1
        for (marker in listOf("setContentView(R.layout.activity_main)", "refreshUi()", "updateButtonLabels()",
            "requestTelemetryPermissionsIfManaged()", "handleEnrollmentLink(intent)",
            "handleConfigLink(intent)", "registerUnenrolledReceiver()")) {
            val pos = startup.indexOf(marker)
            assertTrue("startup reordered: $marker", pos > previous)
            previous = pos
        }
        for (marker in listOf("setIntent(intent)", "stopUiTicking()", "startUiTicking()",
            "registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)",
            "requestPermissions(missing.toTypedArray(), TELEMETRY_PERMISSION_REQUEST)",
            "startActivityForResult(intent, REQUEST_PROVISION_PROFILE)",
            "override fun onActivityResult(", "EnrollmentWorker.enroll(this, server, token, assignmentTo, mode)")) {
            assertTrue("missing lifecycle/action: $marker", src.contains(marker))
        }
    }

    @Test fun catalogStatusKeepsRemovalAndInstalledLookupBeforeVersionComparison() {
        val status = activity().substringAfter("private fun statusOf(app: JSONObject): AppStatus {")
            .substringBefore("private fun createAppCard(")
        var previous = -1
        for (marker in listOf("val catalogPackageName = app.optString(\"package_name\")",
            "DpcConfig.installedPackage(this, catalogPackageName) ?: catalogPackageName",
            "if (isRemovedOrHidden(installedPackageName)) return AppStatus.INSTALL",
            "installedVersionCode(installedPackageName) ?: return AppStatus.INSTALL",
            "CatalogPresentation.statusForInstalledVersion(app, installedVersion)")) {
            val position = status.indexOf(marker)
            assertTrue("missing/reordered $marker", position > previous)
            previous = position
        }
        val version = presentation()
        assertTrue(version.indexOf("app.optString(\"real_version_code\")") <
            version.indexOf("app.optString(\"version_code\").toLongOrNull()"))
        assertTrue(version.contains("availableVersion != null && availableVersion > installedVersion"))
    }
}
