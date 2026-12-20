package io.nexora.mock.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SftpPathTest {
    @Test
    fun quotesJschPatternsWithoutChangingUnixPaths() {
        assertEquals("/", sftpGlobLiteral("/"))
        assertEquals("/home/operator/.config", sftpGlobLiteral("/home/operator/.config"))
        assertEquals("/data/a\\*b\\?c\\\\d", sftpGlobLiteral("/data/a*b?c\\d"))
    }

    @Test
    fun rejectsAmbiguousPathsAndControlCharacters() {
        listOf("home/operator", "/home/..", "/home/./operator", "/home//operator",
            "/home/operator/", "/home/new\nname", "/home/malformed\uFFFD").forEach { value ->
            assertEquals(SftpFailure.Kind.INVALID_PATH,
                assertThrows(SftpFailure::class.java) { sftpGlobLiteral(value) }.kind)
        }
    }
}
