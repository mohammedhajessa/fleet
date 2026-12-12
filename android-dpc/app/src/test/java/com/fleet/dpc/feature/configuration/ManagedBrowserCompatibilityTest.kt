package com.fleet.dpc.feature.configuration

import com.fleet.dpc.feature.devicepolicy.BrowserPackageVersion
import com.fleet.dpc.feature.devicepolicy.ManagedBrowserCompatibility
import org.junit.Assert.*
import org.junit.Test

class ManagedBrowserCompatibilityTest {
    @Test fun actualBraveAppVersionIsNotChromiumMajorOne() {
        assertEquals(155, ManagedBrowserCompatibility.chromiumMajor("com.brave.browser",
            BrowserPackageVersion("1.97.59",429705904)))
    }

    @Test fun chromeKeepsItsOwnVersionScaleAtBothPolicyBoundaries() {
        for (major in listOf(85,86,130,131,155)) {
            assertEquals(major, ManagedBrowserCompatibility.chromiumMajor("com.android.chrome",
                BrowserPackageVersion("$major.0.0.0",1)))
        }
    }

    @Test fun noHeuristicForUnknownOrMalformedBraveVersions() {
        for (version in listOf(null,"","1","1.0.0","1.97.58","1.97.60","1.98.0","155.0.0.0","1.97.59-beta","not-a-version")) {
            val failure=assertThrows(UnsupportedOperationException::class.java) {
                ManagedBrowserCompatibility.chromiumMajor("com.brave.browser",BrowserPackageVersion(version,1))
            }
            assertTrue(failure.message!!.contains("no audited Chromium mapping"))
        }
    }

    @Test fun missingUnknownAndMalformedChromeAreDistinctFailures() {
        for (pkg in ManagedBrowserCompatibility.packages) {
            val missing=assertThrows(UnsupportedOperationException::class.java) { ManagedBrowserCompatibility.chromiumMajor(pkg,null) }
            assertTrue(missing.message!!.contains("not installed"))
        }
        assertThrows(UnsupportedOperationException::class.java) {
            ManagedBrowserCompatibility.chromiumMajor("org.mozilla.firefox",BrowserPackageVersion("155.0.0.0",1))
        }
        for (version in listOf(null,"","131","131.0","abc","-131.0.0.0","2147483648.0.0.0")) {
            assertThrows(UnsupportedOperationException::class.java) {
                ManagedBrowserCompatibility.chromiumMajor("com.android.chrome",BrowserPackageVersion(version,1))
            }
        }
    }

    @Test fun diagnosticDoesNotEchoArbitraryMetadata() {
        val description=ManagedBrowserCompatibility.description("com.brave.browser",BrowserPackageVersion("https://user:secret@example.org",1))
        assertFalse(description.contains("secret"))
        assertTrue(description.contains("appVersion=unknown"))
    }
}
