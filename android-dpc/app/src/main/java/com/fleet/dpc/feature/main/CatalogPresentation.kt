package com.fleet.dpc.feature.main

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Presentation decisions for the app catalog.
 *
 * `MainActivity` owns views, network access and user actions; this object only
 * classifies catalog entries and formats display values.
 */
internal object CatalogPresentation {
    /** Installation state of a catalog app on this device. */
    enum class AppStatus { INSTALLED, UPDATE, INSTALL }

    /**
     * Compares the available catalog version with [installedVersion].
     *
     * Package visibility checks stay in the activity; only version precedence is
     * decided here.
     */
    fun statusForInstalledVersion(app: JSONObject, installedVersion: Long): AppStatus {
        val availableVersion = app.optString("real_version_code")
            .takeIf { it.isNotBlank() }?.toLongOrNull()
            ?: app.optString("version_code").toLongOrNull()
        return if (availableVersion != null && availableVersion > installedVersion) {
            AppStatus.UPDATE
        } else {
            AppStatus.INSTALLED
        }
    }

    /** Catalog entries grouped by installation state. */
    class Groups(
        val updates: List<JSONObject>,
        val notInstalled: List<JSONObject>,
        val installed: List<JSONObject>,
    )

    /** Partitions [apps] into update, not-installed and installed groups. */
    fun group(apps: JSONArray, statusOf: (JSONObject) -> AppStatus): Groups {
        val updates = mutableListOf<JSONObject>()
        val notInstalled = mutableListOf<JSONObject>()
        val installed = mutableListOf<JSONObject>()

        for (index in 0 until apps.length()) {
            val app = apps.optJSONObject(index) ?: continue
            when (statusOf(app)) {
                AppStatus.UPDATE -> updates.add(app)
                AppStatus.INSTALL -> notInstalled.add(app)
                AppStatus.INSTALLED -> installed.add(app)
            }
        }

        return Groups(updates, notInstalled, installed)
    }

    /** Trims and lowercases search input for matching. */
    fun normalizeQuery(text: CharSequence?): String = text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()

    /** Builds the lowercase search key from app name and package name. */
    fun searchKey(app: JSONObject): String {
        val name = app.optString("app_name")
        val packageName = app.optString("package_name")
        return "$name $packageName".lowercase(Locale.US)
    }

    /** Whether [query] is empty or occurs in [key]. */
    fun matches(query: String, key: String): Boolean = query.isEmpty() || key.contains(query)

    /** Formats a byte count as MB, KB or B using 1024-based units. */
    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
