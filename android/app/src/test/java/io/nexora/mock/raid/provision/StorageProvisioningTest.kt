package io.nexora.mock.raid.provision

import io.nexora.mock.ssh.storageAuthorizationCommand
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class StorageProvisioningTest {
    @Test fun serverReportKeepsProtectedDrivesAndInterruptedJobs() {
        val id = "c".repeat(32)
        val revision = "9".repeat(64)
        val report = JSONObject("""
            {"version":1,"account":"owner","at":4000,
            "drives":[{"id":"$id","device":"/dev/sda","model":"Disk","serial":"Sample","bytes":320000000000,
             "revision":"$revision","signatures":["ext4"],"mounts":["/"],"reasons":["operating system"]}],
            "jobs":[{"id":"$id","name":"Sample","target":"/Storage/Sample","stage":"mount","status":"interrupted",
             "completed":["validation","format"],"format_started":true}]}
        """.trimIndent())
        val parsed = decodeProvisionReport(report, "owner")
        assertTrue(parsed.fresh)
        assertFalse(parsed.drives.single().eligible)
        assertTrue(parsed.jobs.single().formatStarted)
        assertNull(parsed.jobs.single().finished)
        assertThrows(IllegalArgumentException::class.java) { decodeProvisionReport(report, "other") }
    }

    @Test fun terminalCommandAcceptsOnlyTheEncodedConfirmedRequest() {
        val id = "a".repeat(32)
        val revision = "b".repeat(64)
        val disk = ProvisionDrive(id, "/dev/sda", "Disk", "Serial", 320000000000L, emptyList(),
            emptyList(), emptyList(), revision)
        val plan = ProvisionPlan("single", "Media Storage", "Media_Storage", "/Storage/Media_Storage",
            "files", "media", "skip", listOf(disk), false, "Media Storage")
        val encoded = plan.encode(id, 4000)
        val request = JSONObject(Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8))
        assertEquals("Media Storage", request.getString("confirmation"))
        assertEquals(revision, request.getJSONArray("devices").getJSONObject(0).getString("revision"))
        assertTrue(storageAuthorizationCommand(encoded).endsWith(" submit $encoded"))
        assertThrows(IllegalArgumentException::class.java) { storageAuthorizationCommand("abc; unrelated") }
    }
}
