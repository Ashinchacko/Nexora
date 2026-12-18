package io.nexora.mock.apps.launcher

import org.junit.Assert.*
import org.junit.Test

class LauncherSafetyTest {
    @Test fun webAddressesAreStrictAndOffline() {
        listOf("http://192.168.1.100:8384", "https://example.com/a?b=c", "http://localhost:3000", "http://[::1]:80/").forEach { assertTrue(it, safeWebUrl(it)) }
        listOf("file:///tmp/x", "javascript:alert(1)", "https://user:pass@example.com", "https://example.com:99999", "https://example.com:", "https://example.com\\@evil.com", "http://", "https://exa mple.com", "https://example.com\n").forEach { assertFalse(it, safeWebUrl(it)) }
    }
    @Test fun importRejectsNonManifestAndUnrecognizedContent() {
        assertNull(parseLocalManifest("PK\u0003\u0004archive".toByteArray()))
        assertNull(parseLocalManifest("{\"format\":\"nexora-app-simulation-v1\",\"catalogId\":\"unknown\"}".toByteArray()))
        assertNull(parseLocalManifest(ByteArray(32769)))
        assertNull(parseLocalManifest("{\"format\":\"nexora-app-simulation-v1\",\"script\":\"rm\"}".toByteArray()))
    }
}
