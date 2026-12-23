package io.nexora.mock.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalSelectionTest {
    @Test fun hitTestingRejectsPaddingOutsideTheActualGrid() {
        assertNull(terminalCellAt(-0.1f, 9f, 3))
        assertNull(terminalCellAt(27f, 9f, 3))
        assertEquals(0, terminalCellAt(0f, 9f, 3))
        assertEquals(2, terminalCellAt(26.99f, 9f, 3))
    }

    @Test fun toolbarUsesTheOtherSideWhenNeededAndStaysAboveTheKeyboard() {
        assertEquals(28f, terminalToolbarTop(82f, 100f, 200f, 44f, 10f))
        assertEquals(33f, terminalToolbarTop(3f, 23f, 200f, 44f, 10f))
        assertEquals(10f, terminalToolbarTop(10f, 40f, 54f, 44f, 10f))
        assertEquals(0f, terminalToolbarTop(0f, 16f, 22f, 44f, 10f))
    }

    @Test fun pasteNeverSendsReturnAndRejectsTerminalControlSequences() {
        assertEquals("printf hi", terminalPasteText("printf hi\r\n"))
        assertEquals("one two three", terminalPasteText("one\r\ntwo\rthree\n"))
        assertEquals("one\ttwo", terminalPasteText("one\ttwo"))
        assertNull(terminalPasteText("\n\r"))
        assertNull(terminalPasteText("prefix\u001b[201~suffix"))
        assertNull(terminalPasteText("a".repeat(16_385)))
    }
}
