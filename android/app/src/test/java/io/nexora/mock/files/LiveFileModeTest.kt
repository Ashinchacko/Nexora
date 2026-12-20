package io.nexora.mock.files

import io.nexora.mock.files.ui.symbolicLinuxMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveFileModeTest {
    @Test fun rendersKnownModesAndSpecialBits() {
        assertEquals("---------", symbolicLinuxMode("0"))
        assertEquals("rw-r--r--", symbolicLinuxMode("644"))
        assertEquals("rwxr-xr-x", symbolicLinuxMode("755"))
        assertEquals("rwsr-xr-x", symbolicLinuxMode("4755"))
        assertEquals("rw-r-Sr--", symbolicLinuxMode("2644"))
        assertEquals("rwxrwxrwt", symbolicLinuxMode("1777"))
        assertEquals("--------T", symbolicLinuxMode("1000"))
    }

    @Test fun rejectsMissingAndNonOctalValues() {
        for (mode in listOf("", "unknown", "888", "10755", " 644", "-1")) {
            assertNull(symbolicLinuxMode(mode))
        }
    }
}
