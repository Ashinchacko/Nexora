package io.nexora.mock.driveprotection

import io.nexora.mock.ssh.driveProtectionAuthorizationCommand
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DriveProtectionTest {
    @Test fun parsesVerifiedRiskAndKeepsUnknownExplicit() {
        val report = decodeProtection(JSONObject("""
            {"version":1,"enabled":true,"observed_at":1700000000,"countdown_seconds":120,
             "devices":[{"device_id":"d","model":"Example disk","storage":["Mirror"],"temperature_celsius":34}],
             "incidents":[{"id":"0123456789abcdef","device_id":"d","drive":"Example disk","storage":["Mirror"],
             "risk":"high","first_seen":1699999800,"acknowledged":true,"shutdown_at":1700000120,
             "shutdown_state":"deferred","active":true}]}
        """.trimIndent()))
        assertEquals("Health unknown", protectionRisk(report.devices.single().risk))
        assertEquals("High risk", protectionRisk(report.incidents.single().risk))
        assertEquals(listOf("Mirror"), report.incidents.single().storage)
        assertEquals(1700000120L, report.incidents.single().shutdownAt)
        assertTrue(report.incidents.single().acknowledged)
    }

    @Test fun authorizesOnlyFixedCommandsAndValidIncidentIdentifiers() {
        val prompt = "[NEXORA_SUDO_0123456789abcdef0123456789abcdef]"
        val command = driveProtectionAuthorizationCommand("acknowledge", "0123456789abcdef", prompt)
        assertTrue(command.endsWith(" control acknowledge 0123456789abcdef"))
        listOf(";", " ", "../", "'").forEach {
            assertTrue(runCatching { driveProtectionAuthorizationCommand("acknowledge", it, prompt) }.isFailure)
        }
        assertTrue(runCatching { driveProtectionAuthorizationCommand("poweroff", null, prompt) }.isFailure)
        assertTrue(runCatching { driveProtectionAuthorizationCommand("enable", "0123456789abcdef", prompt) }.isFailure)
    }
}
