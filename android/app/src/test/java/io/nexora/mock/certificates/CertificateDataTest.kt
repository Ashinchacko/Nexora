package io.nexora.mock.certificates

import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CertificateDataTest {
    @Test fun decodesGroupedEndpointsAndRendersOnlyHttpsLinks() {
        val snapshot = CertificateSnapshot.decode(JSONObject("""
            {"applications":[{"id":"podman-photo","name":"Photos","endpoints":[
                {"id":"11111111111111111111111111111111","managed":true,"scheme":"http",
                 "host_port":2283,"container_port":2283,"status":"managed","url":"https://100.64.0.10:20000"},
                {"id":"22222222222222222222222222222222","managed":false,"scheme":"https",
                 "host_port":2284,"status":"untrusted","url":"http://100.64.0.10:2284"},
                {"id":"bad","host_port":2285,"scheme":"http","status":"unsecured"}
            ]}]}
        """))
        val endpoints = snapshot.apps.single().endpoints
        assertEquals(2, endpoints.size)
        assertTrue(endpoints[0].secured)
        assertTrue(endpoints[0].autoRenew)
        assertEquals("https://100.64.0.10:20000", endpoints[0].url)
        assertFalse(endpoints[1].canEnable)
        assertNull(endpoints[1].url)
    }

    @Test fun publicExportRejectsPrivateKeyAndMixedPem() {
        val certificate = "-----BEGIN CERTIFICATE-----\nYWJj\n-----END CERTIFICATE-----\n"
        val key = "-----BEGIN PRIVATE KEY-----\nYWJj\n-----END PRIVATE KEY-----\n"
        assertNotNull(PublicCertificate.decode(JSONObject().put("pem", certificate)).pem)
        assertNull(PublicCertificate.decode(JSONObject().put("pem", key)).pem)
        assertNull(PublicCertificate.decode(JSONObject().put("pem", certificate + key)).pem)
    }

    @Test fun noticesHaveStableIdentitiesAcrossRefresh() {
        val now = Instant.parse("2026-12-14T10:00:00Z")
        val app = CertificateApp("app", "Photos", listOf(CertificateEndpoint(
            "a".repeat(32), 2283, 2283, "127.0.0.1", "http", "expiring", true, null,
            PublicCertificate("name", "ca", emptyList(), now, now.plusSeconds(3600), "fingerprint", null), true,
        )))
        val snapshot = CertificateSnapshot(listOf(app), null, emptyList(), null)
        val first = certificateNotices(snapshot, now).single()
        val later = certificateNotices(snapshot, now.plusSeconds(600)).single()
        assertEquals(first.id, later.id)
        assertEquals("expiring", later.kind)
        assertTrue(certificateNotices(snapshot.copy(error = "unavailable"), now).isEmpty())
    }
}
