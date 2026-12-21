package io.nexora.mock.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalPasteTest {
    @Test fun singleLineIsPreserved() {
        assertEquals(TerminalPaste.Ready("  echo é  "), prepareTerminalPaste("  echo é  "))
    }

    @Test fun multilineAndTabRequireReviewAndCannotEmitAnEnterKey() {
        assertEquals(TerminalPaste.Review("echo one echo two  end"),
            prepareTerminalPaste("echo one\r\necho two\n\tend\r"))
    }

    @Test fun controlCharactersAreRejected() {
        listOf("\u001b[201~", "text\u0003", "text\u007f", "text\u0085").forEach {
            assertEquals(TerminalPaste.Unsafe, prepareTerminalPaste(it))
        }
    }
}
