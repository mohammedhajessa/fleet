package com.fleet.dpc.feature.devicepolicy

internal data class BrowserPackageVersion(val versionName: String?, val versionCode: Long)

/** Version compatibility is evidence for delivery, never proof of browser enforcement. */
internal object ManagedBrowserCompatibility {
    val packages = setOf("com.android.chrome", "com.brave.browser")

    // Exact upstream source audit, not a heuristic such as Brave minor + an offset.
    // brave-core v1.97.59 -> commit c7357bfd2a76c2467ba1ae62593a81ae92c05205,
    // package.json config.projects.chrome.tag = 155.0.8059.85.
    // Unknown Brave builds must be audited before they can enter this table.
    private val braveEngines = mapOf("1.97.59" to 155)

    fun chromiumMajor(packageName: String, installed: BrowserPackageVersion?): Int {
        if (packageName !in packages) throw UnsupportedOperationException("managedBrowser: no audited adapter for package $packageName")
        if (installed == null) throw UnsupportedOperationException("managedBrowser package is not installed: $packageName")
        val version = installed.versionName
        return when (packageName) {
            "com.android.chrome" -> {
                if (version == null || !version.matches(Regex("[0-9]+(\\.[0-9]+){3}"))) {
                    throw UnsupportedOperationException("Chrome Chromium version cannot be determined from package metadata")
                }
                version.substringBefore('.').toIntOrNull()
                    ?: throw UnsupportedOperationException("Chrome Chromium version exceeds the supported range")
            }
            else -> braveEngines[version] ?: throw UnsupportedOperationException(
                "Brave release has no audited Chromium mapping; Brave's 1.x app version is not its Chromium version (inspect brave://version)")
        }
    }

    fun description(packageName: String, installed: BrowserPackageVersion?): String {
        // Version metadata is public, but malformed arbitrary metadata is not echoed to errors.
        val version = installed?.versionName?.takeIf { it.matches(Regex("[0-9]+(\\.[0-9]+){1,3}")) } ?: "unknown"
        return "$packageName appVersion=$version versionCode=${installed?.versionCode ?: 0}"
    }
}
