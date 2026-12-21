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

    @Test fun offlineRenewAndDeleteStayScopedToTheSelectedEndpoint() {
        val before = demoCertificates()
        val endpoint = before.apps.first().endpoints.single()
        assertTrue(endpoint.managed)
        assertEquals(18443, endpoint.httpsPort())
        val after = simulateCertificate(before, "renew", endpoint.id)
        val renewed = after.apps.first().endpoints.single()
        assertEquals(endpoint.url, renewed.url)
        assertTrue(renewed.certificate!!.notAfter!!.isAfter(endpoint.certificate!!.notAfter))
        val deleted = simulateCertificate(after, "remove", endpoint.id)
        val remaining = deleted.apps.first().endpoints.single()
        assertTrue(remaining.canEnable)
        assertNull(remaining.url)
        assertEquals(before.apps.drop(1), deleted.apps.drop(1))
        assertEquals(before.ca, deleted.ca)
    }
}
