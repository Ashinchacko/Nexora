package io.nexora.mock.certificates

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class CertificatePresentationTest {
    @Test fun bundledBrandArtMatchesKnownApps() {
        assertEquals("immich", CertificateApp("opaque", "Immich", emptyList()).iconKey())
        assertEquals("nextcloud", CertificateApp("opaque", "Nextcloud", emptyList()).iconKey())
        assertNull(CertificateApp("opaque", "Unknown private application", emptyList()).iconKey())
    }

    @Test fun validityNeverRoundsAnUnexpiredCertificateToZeroDays() {
        val now = Instant.parse("2026-12-21T00:00:00Z")
        assertNull(certificateValidity(null, now))
        assertEquals("Expired", certificateValidity(now, now))
        assertEquals("Less than 1 day left", certificateValidity(now.plusSeconds(1), now))
        assertEquals("1 day left", certificateValidity(now.plusSeconds(86400), now))
    }

    @Test fun operationFeedbackUsesTheRecordedResult() {
        val renewed = CertificateJob("receipt", "renew", "succeeded", "endpoint", "", 0)
        assertEquals("Certificate renewed.", certificateResultMessage(renewed))
        assertEquals("Certificate renewal could not be verified.", certificateResultMessage(renewed.copy(state = "failed")))
    }
}
