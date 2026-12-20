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

    @Test fun reviewedDeletionRequiresExactNameAndAcknowledgment() {
        val uuid = "84b2257d-9ecd-42e6-956e-0d4acb7faa82"
        val id = "d".repeat(32)
        val revision = "7".repeat(64)
        val fixture = JSONObject("""
            {"version":1,"account":"owner","at":4000,"drives":[],
             "deletion_candidates":[{"uuid":"$uuid","name":"Media","profile":"raid1","mount":"/Storage/media",
              "mounts":["/Storage/media"],"members":[{"path":"/dev/sda","model":"Disk A","serial":"A"},
              {"path":"/dev/sdb","model":"Disk B","serial":"B"}],
              "total_bytes":320000000000,"used_bytes":120000000000,"snapshot_count":2,
              "dependencies":[],"blockers":[],"review_id":"$revision"}],
             "jobs":[{"id":"$id","name":"Media","target":"/Storage/media","uuid":"$uuid","operation":"delete",
              "stage":"signatures","status":"partial","completed":["unmount"],"released":["/dev/sda"]}]}
        """.trimIndent())
        val state = decodeProvisionReport(fixture, "owner")
        val review = state.deletionReviews.single()
        assertTrue(review.confirmed("Media", true))
        assertFalse(review.confirmed("media", true))
        assertFalse(review.confirmed("Media", false))
        assertFalse(review.copy(blockers = listOf("Busy filesystem")).confirmed("Media", true))
        assertFalse(review.copy(snapshotCount = null).confirmed("Media", true))
        val encoded = review.encode(id, state.serverAt)
        val request = JSONObject(Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8))
        assertEquals(setOf("id", "delete", "review", "reviewed_at"), request.keys().asSequence().toSet())
        assertEquals(uuid, request.getString("delete"))
        assertEquals(revision, request.getString("review"))
        assertEquals(4000, request.getInt("reviewed_at"))
        assertTrue(storageAuthorizationCommand(encoded).endsWith(" submit $encoded"))
        val job = state.jobs.single()
        assertTrue(job.isDeletion)
        assertEquals(uuid, job.fsid)
        assertEquals(listOf("/dev/sda"), job.released)
    }

    @Test fun malformedDeletionReviewDoesNotInvalidateOlderStorageFields() {
        val state = decodeProvisionReport(JSONObject("""
            {"version":1,"account":"owner","at":4000,"drives":[],"jobs":[],
             "deletion_candidates":[{"uuid":"wrong","members":[]}]}
        """.trimIndent()), "owner")
        assertTrue(state.fresh)
        assertTrue(state.deletionReviews.isEmpty())
    }

    @Test fun blockedReviewWithoutFingerprintDisplaysItsReasonAndCannotBeSubmitted() {
        val state = decodeProvisionReport(JSONObject("""
            {"version":1,"account":"owner","at":4000,"drives":[],"jobs":[],
             "deletion_candidates":[{"uuid":"84b2257d-9ecd-42e6-956e-0d4acb7faa82","name":"Media",
              "mount":"/Storage/media","mounts":["/Storage/media"],"members":[],"dependencies":[],
              "blockers":["A backup repository exists on the array."]}]}
        """.trimIndent()), "owner")
        val review = state.deletionReviews.single()
        assertEquals("A backup repository exists on the array.", review.blockers.single())
        assertFalse(review.confirmed("Media", true))
        assertThrows(IllegalArgumentException::class.java) { review.encode("d".repeat(32), state.serverAt) }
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
