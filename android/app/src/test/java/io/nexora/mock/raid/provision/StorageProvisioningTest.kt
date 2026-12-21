package io.nexora.mock.raid.provision

import io.nexora.mock.ssh.storageBackgroundAuthorizationCommand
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
        assertFalse(parsed.drives.single().canWipe)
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
        assertTrue(review.copy(profile = "raid0", members = review.members.take(1)).confirmed("Media", true))
        assertFalse(review.copy(members = review.members.take(1)).confirmed("Media", true))
        val standalone = review.copy(profile = "single", members = review.members.take(1))
        assertTrue(standalone.confirmed("Media", true))
        val removal = JSONObject(String(Base64.getUrlDecoder().decode(standalone.encode(id, state.serverAt)),
            Charsets.UTF_8))
        assertEquals(uuid, removal.getString("remove"))
        assertFalse(removal.has("delete"))
        val encoded = review.encode(id, state.serverAt)
        val request = JSONObject(Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8))
        assertEquals(setOf("id", "delete", "review", "reviewed_at", "confirm"), request.keys().asSequence().toSet())
        assertEquals("Media", request.getString("confirm"))
        assertEquals(uuid, request.getString("delete"))
        assertEquals(revision, request.getString("review"))
        assertEquals(4000, request.getInt("reviewed_at"))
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

    @Test fun compactRequestContainsOnlyReviewedStorageInputs() {
        val id = "a".repeat(32)
        val revision = "b".repeat(64)
        val disk = ProvisionDrive(id, "/dev/sda", "Disk", "Serial", 320000000000L, emptyList(),
            emptyList(), emptyList(), revision)
        val plan = ProvisionPlan("single", "Media_Storage", listOf(disk), false, "Media_Storage")
        val encoded = plan.encode(id, 4000)
        val request = JSONObject(Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8))
        assertEquals(setOf("id", "name", "profile", "drives", "erase", "confirm", "reviewed_at"),
            request.keys().asSequence().toSet())
        assertEquals("Media_Storage", request.getString("name"))
        assertEquals("Media_Storage", request.getString("confirm"))
        assertEquals(revision, request.getJSONArray("drives").getJSONObject(0).getString("revision"))
        assertFalse(plan.copy(profile = "raid1").confirmed)
        val raid0 = plan.copy(profile = "raid0")
        assertTrue(raid0.confirmed)
        val second = disk.copy(id = "c".repeat(32), device = "/dev/sdb")
        val third = disk.copy(id = "d".repeat(32), device = "/dev/sdc")
        assertTrue(raid0.copy(drives = listOf(disk, second)).confirmed)
        assertFalse(raid0.copy(drives = listOf(disk, disk)).confirmed)
        assertTrue(plan.copy(profile = "raid1", drives = listOf(disk, second, third)).confirmed)
        assertTrue(plan.copy(profile = "raid10", drives = listOf(disk, second, third)).confirmed)
        assertFalse(plan.copy(profile = "raid10", drives = listOf(disk, second)).confirmed)
        assertFalse(plan.copy(confirmation = "media_storage").confirmed)
        assertFalse(plan.copy(drives = listOf(disk.copy(signatures = listOf("Btrfs")))).confirmed)
        assertTrue(plan.copy(erase = true, drives = listOf(disk.copy(signatures = listOf("Btrfs")))).confirmed)
        assertFalse(plan.copy(erase = true, drives = listOf(disk.copy(reasons = listOf("System disk")))).confirmed)
        assertTrue(validProvisionName("general_storage"))
        assertFalse(validProvisionName("../Storage"))
    }

    @Test fun freshReportExplainsConflictsAndReleasesNamesWithoutDroppingHistory() {
        val id = "a".repeat(32)
        val report = JSONObject("""
            {"version":1,"account":"owner","at":5000,"storage_changed_at":4900,"drives":[],
             "unavailable_names":["current"],"name_conflicts":{"current":"fstab"},
             "jobs":[{"id":"$id","name":"General_Storage","target":"/Storage/main","stage":"complete",
             "status":"succeeded","operation":"delete","finished":4900,"completed":["complete"]}]}
        """.trimIndent())
        val decoded = decodeProvisionReport(report, "owner")
        assertNull(decoded.nameConflict("General_Storage"))
        assertNull(decoded.nameConflict("main"))
        assertEquals("A startup mount entry uses this name or location.", decoded.nameConflict("CURRENT"))
        assertEquals(4900L, decoded.latestStorageChange)
        assertEquals(id, decoded.jobs.single().id)
        report.remove("name_conflicts")
        report.remove("storage_changed_at")
        val legacy = decodeProvisionReport(report, "owner")
        assertNotNull(legacy.nameConflict("general_storage"))
        assertNotNull(legacy.nameConflict("current"))
        assertEquals(4900L, legacy.latestStorageChange)
    }

    @Test fun backgroundCommandBindsTheFixedWorkerAndSingleSudoChallenge() {
        val challenge = "[NEXORA_SUDO_${"a".repeat(32)}]"
        val command = storageBackgroundAuthorizationCommand("dGVzdA", challenge)
        assertTrue(command.startsWith("/usr/bin/sudo -k -S -p '$challenge' -- "))
        assertTrue(command.endsWith(" submit-background dGVzdA"))
        assertThrows(IllegalArgumentException::class.java) { storageBackgroundAuthorizationCommand("abc; unrelated", challenge) }
        assertThrows(IllegalArgumentException::class.java) { storageBackgroundAuthorizationCommand("dGVzdA", "'; unrelated") }
    }

    @Test fun storageControlsRequireExplicitBackgroundAuthorizationSupport() {
        val legacy = JSONObject("""{"version":1,"account":"owner","at":4000,"drives":[],"jobs":[]}""")
        assertFalse(decodeProvisionReport(legacy, "owner").authorizationAvailable)
        val supported = legacy.put("auth_background", true)
        val current = decodeProvisionReport(supported, "owner")
        assertTrue(current.authorizationAvailable)
        assertFalse(current.wipeDrive)
        assertFalse(current.removeStandalone)
        assertTrue(decodeProvisionReport(supported.put("remove_standalone", true), "owner").removeStandalone)
        assertTrue(decodeProvisionReport(supported.put("wipe_drive", true), "owner").wipeDrive)
    }
}
