package io.nexora.mock.transport

import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class AndroidVaultTest {
    private val binding = sessionBinding("one", "https://example.test", "server")
    private fun key() = KeyGenerator.getInstance("AES").generateKey()

    @Test fun randomizedAndAuthenticated() {
        val key = key()
        val sealed = SessionCipher.seal(key, binding, "fixture")
        assertEquals("fixture", SessionCipher.open(key, binding, sealed))
        assertFalse(sealed.contentEquals(SessionCipher.seal(key, binding, "fixture")))
        sealed[0] = sealed[0].inc()
        assertThrows(AEADBadTagException::class.java) { SessionCipher.open(key, binding, sealed) }
    }

    @Test fun rejectsKeyAndPairingChanges() {
        val original = key()
        val sealed = SessionCipher.seal(original, binding, "fixture")
        assertThrows(AEADBadTagException::class.java) { SessionCipher.open(key(), binding, sealed) }
        for (other in listOf(
            sessionBinding("two", "https://example.test", "server"),
            sessionBinding("one", "https://other.test", "server"),
            sessionBinding("one", "https://example.test", "replacement"),
        )) {
            assertThrows(AEADBadTagException::class.java) { SessionCipher.open(original, other, sealed) }
        }
    }
}
