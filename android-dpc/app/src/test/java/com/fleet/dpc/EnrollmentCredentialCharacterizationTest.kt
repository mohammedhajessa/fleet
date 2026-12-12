package com.fleet.dpc

import com.fleet.dpc.feature.enrollment.EnrollmentCredential
import com.fleet.dpc.feature.enrollment.EnrollmentWorker
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pre-extraction fixtures now exercise the production enrollment-owned parser directly. */
class EnrollmentCredentialCharacterizationTest {
    private fun normalize(raw: String): String = EnrollmentCredential.normalize(raw)

    @Test fun bootstrapNormalizesBeforePostingWithoutChangingFallback() {
        val worker = listOf(File("src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/enrollment/EnrollmentWorker.kt")).first { it.isFile }.readText()
        val bootstrap = worker.substringAfter("private fun resolveCredential(").substringBefore("fun deviceIdentifier(")
        assertTrue(bootstrap.contains("val credential = EnrollmentCredential.normalize(secret)"))
        assertTrue(bootstrap.indexOf("EnrollmentCredential.normalize(secret)") < bootstrap.indexOf("DpcApi.post(serverUrl, \"/api/v1/fleet/android_dpc/bootstrap\", body)"))
        assertTrue(bootstrap.contains("put(\"assignment_to\", assignmentTo)"))
        assertTrue(bootstrap.contains("serverUrl to credential"))
    }

    @Test fun bareSecretAndPlusAreNotFormDecoded() {
        assertEquals("a+b/c=", normalize("  a+b/c=  "))
        assertEquals("", normalize(" \t "))
    }

    @Test fun encodedSecretAndWholeLinkKeepTheOriginalParsingRules() {
        assertEquals("a/b+c=", normalize(" a%2Fb%2Bc%3D "))
        assertEquals("a/b+c=", normalize("https://fleet.example/enroll?enroll_secret=a%2Fb%2Bc%3D&mode=do"))
        assertEquals("one", normalize("https://fleet.example/enroll?enroll_secret=one#fragment"))
    }

    @Test fun malformedEscapesAndNonLinkTextRemainUnchanged() {
        assertEquals("a%2G%", normalize("a%2G%"))
        assertEquals("https://fleet.example/other?token=x", normalize("https://fleet.example/other?token=x"))
        assertEquals("abca", normalize("abc%61"))
    }
}
