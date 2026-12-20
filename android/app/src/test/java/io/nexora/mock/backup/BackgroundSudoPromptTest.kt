package io.nexora.mock.backup

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundSudoPromptTest {
    @Test fun onlyAnExactLineStartChallengeMatchesAcrossReads() {
        val marker = "[NEXORA_SUDO_123456]"
        val prompt = BackgroundSudoPrompt(marker)
        fun matches(text: String) = text.count { prompt.feed(it.code) }
        assertEquals(0, matches("prefix:$marker\nPassword: \n[NEXORA_SUDO_000000]\n"))
        assertEquals(0, matches("[NEXORA_SUDO_"))
        assertEquals(1, matches("123456]"))
        assertEquals(0, matches(marker))
        assertEquals(1, matches("\n$marker"))
    }

    @Test fun passwordWritesUtf8AndClearsTheCallerArray() {
        val password = charArrayOf('a', 'é')
        val stream = ByteArrayOutputStream()
        assertTrue(stream.sendBackupPassword(password))
        assertEquals("aé\n", stream.toString("UTF-8"))
        assertTrue(password.all { it == '\u0000' })
    }

    @Test fun invalidOrOversizedPasswordsNeverReachTheStream() {
        val stream = ByteArrayOutputStream()
        for (password in listOf(charArrayOf('a', '\n'), CharArray(600) { 'ß' }, charArrayOf('\uD800'))) {
            assertFalse(stream.sendBackupPassword(password))
            assertTrue(password.all { it == '\u0000' })
        }
        assertEquals(0, stream.size())
    }

    @Test fun failureToSendStillClearsBothPasswordBuffers() {
        var encoded: ByteArray? = null
        val stream = object : OutputStream() {
            override fun write(value: Int) = error("The password must use the bounded buffer")
            override fun write(buffer: ByteArray, offset: Int, count: Int) {
                encoded = buffer
                throw IOException("Disconnected")
            }
        }
        val password = charArrayOf('x')
        try {
            stream.sendBackupPassword(password)
            error("Expected a write failure")
        } catch (_: IOException) {
            assertTrue(password.all { it == '\u0000' })
            assertTrue(checkNotNull(encoded).all { it == 0.toByte() })
        }
    }
}
