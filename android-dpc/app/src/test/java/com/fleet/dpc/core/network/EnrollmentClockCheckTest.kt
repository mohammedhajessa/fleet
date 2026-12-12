package com.fleet.dpc.core.network

import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrollmentClockCheckTest {
    @Test
    fun reportsSignedClockOffsetInWholeMinutes() {
        val date = "Thu, 01 Jan 1970 00:10:00 GMT"
        assertEquals(10, clockSkewFromServerDate(date, 0L))
        assertEquals(-6, clockSkewFromServerDate(date, 16 * 60_000L))
        assertNull(clockSkewFromServerDate("not an HTTP date", 0L))
    }

    @Test
    fun doesNotProbeCleartextOrUserInfo() {
        assertNull(serverTimeSkewMinutes("http://fleet.invalid"))
        assertNull(serverTimeSkewMinutes("https://fixture@fleet.invalid"))
        assertNull(serverTimeSkewMinutes("https://fleet.invalid/?token=fixture"))
    }

    @Test
    fun distinguishesCertificateDatesFromOtherTlsFailures() {
        fun wrap(cause: Throwable) = SSLHandshakeException("fixture handshake").apply { initCause(cause) }
        assertTrue(isCertificateDateFailure(wrap(CertificateExpiredException())))
        assertTrue(isCertificateDateFailure(wrap(CertificateNotYetValidException())))
        assertTrue(isCertificateDateFailure(wrap(CertPathValidatorException(
            "fixture", null, null, -1, CertPathValidatorException.BasicReason.EXPIRED,
        ))))
        assertFalse(isCertificateDateFailure(SSLHandshakeException("fixture unrelated failure")))
    }
}
