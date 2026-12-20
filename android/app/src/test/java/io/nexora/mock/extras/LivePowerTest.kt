package io.nexora.mock.extras

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePowerTest {
    @Test fun restartNeedsChangedVerifiedBootEvenAfterAnOutage() {
        assertFalse(verifiedPowerReturn("reboot", "original", "original", true))
        assertFalse(verifiedPowerReturn("reboot", "original", "", true))
        assertTrue(verifiedPowerReturn("reboot", "original", "new-boot", false))
    }

    @Test fun shutdownRecoveryNeedsAnObservedDisconnectionOrNewBoot() {
        assertFalse(verifiedPowerReturn("shutdown", "original", "original", false))
        assertTrue(verifiedPowerReturn("shutdown", "original", "original", true))
    }

    @Test fun controlsRequireBothPermissionsAndAUsableTicket() {
        val status = PowerStatus("host", "boot", "a".repeat(32), true, false, "", "", "")
        assertTrue(status.permits(PowerCommand.Restart))
        assertFalse(status.permits(PowerCommand.Shutdown))
        assertFalse(status.copy(ticket = "").permits(PowerCommand.Restart))
        assertFalse(status.copy(boot = "").permits(PowerCommand.Restart))
    }
}
