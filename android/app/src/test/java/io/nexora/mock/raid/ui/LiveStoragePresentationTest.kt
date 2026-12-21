package io.nexora.mock.raid.ui

import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageEvent
import io.nexora.mock.StorageFilesystem
import io.nexora.mock.StorageMember
import io.nexora.mock.StorageRaid
import io.nexora.mock.StorageSample
import io.nexora.mock.StorageUiState
import io.nexora.mock.raid.provision.ProvisionJob
import io.nexora.mock.raid.provision.ProvisionState
import io.nexora.mock.home.liveSelection
import io.nexora.mock.home.liveSpaces
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class LiveStoragePresentationTest {
    private val data = StorageDevice(id = "data", name = "sda", capacityBytes = 500, read = 900.0)
    private val system = StorageDevice(id = "system", name = "sdb", system = true, capacityBytes = 150,
        filesystems = listOf(StorageFilesystem("btrfs", listOf("/", "/home"), 100, 20, 78)))
    private val array = StorageDevice(id = "array", name = "md123", capacityBytes = 250,
        raid = StorageRaid(health = "degraded", members = listOf(
            StorageMember(2, data.id, "sda1", "active", 250, "partition"),
            StorageMember(3, system.id, "sdb", "missing"),
        )))

    @Test fun selectionUsesStableIdAndFilesystemDenominator() {
        val spaces = liveSpaces(listOf(data, system, array))
        val selected = requireNotNull(liveSelection(spaces, ""))
        assertEquals(system.id, selected.id)
        assertEquals(100L, selected.total)
        assertEquals(20L, selected.used)
        val renamed = data.copy(name = "sdc")
        val restored = requireNotNull(liveSelection(liveSpaces(listOf(system, renamed)), data.id))
        assertEquals(renamed, restored.device)
        val incomplete = system.copy(filesystems = listOf(system.filesystems.single().copy(totalBytes = null)))
        assertNull(liveSpaces(listOf(incomplete)).single().used)
        assertNull(liveSpaces(listOf(incomplete)).single().available)
        assertFalse(restored.usedComplete)
        assertNull(restored.used)
        assertNull(liveSelection(emptyList(), system.id))
        assertEquals("Health unknown", data.statusLabel)
        assertEquals("Degraded", array.statusLabel)
        assertEquals("btrfs-fsid", system.copy(name = "btrfs-fsid").identifier)
    }

    @Test fun partitionHistoryNeverIncludesWholeDiskRatesOrMissingMembers() {
        val member = array.members(listOf(data, system)).single()
        assertEquals("partition", member.id)
        assertEquals("sda1", member.name)
        assertNull(member.read)
        val sample = StorageSample(Instant.EPOCH, 4.0, 0.0)
        val state = StorageUiState(historyId = member.id, history = listOf(sample))
        assertEquals(listOf(sample), state.historyFor(member.id))
        assertTrue(state.historyFor(data.id).isEmpty())
        assertTrue(state.historyFor(null).isEmpty())
        assertTrue(array.members(listOf(system)).isEmpty())
    }

    @Test fun activityShowsOnlyRealArrayAndRelatedDeviceEventsNewestFirst() {
        val first = StorageEvent(Instant.EPOCH, array.id, "Detected")
        val second = StorageEvent(Instant.EPOCH.plusSeconds(1), data.id, "Changed")
        val unrelated = StorageEvent(Instant.EPOCH.plusSeconds(2), "another", "Removed")
        assertTrue(StorageUiState().activityFor(array).isEmpty())
        assertEquals(listOf(second, first), StorageUiState(events = listOf(first, unrelated, second)).activityFor(array))
    }

    @Test fun binaryThroughputPreservesMissingAndZero() {
        assertEquals("Unavailable", ioRate(null))
        assertEquals("0 B/s", ioRate(0.0))
        assertEquals("1 KiB/s", ioRate(1024.0))
        assertEquals("1 MiB/s", ioRate(1048576.0))
        assertEquals("1 GiB/s", ioRate(1073741824.0))
    }

    @Test fun mountedBtrfsLabelsAndMemberPerformance() {
        val mirror = array.copy(name = "btrfs-uuid", model = "Btrfs",
            filesystems = listOf(StorageFilesystem("btrfs", listOf("/Storage/main"), 100, 15, 80, label = "General_Storage")),
            raid = StorageRaid(level = "Btrfs RAID 1", members = listOf(StorageMember(deviceId = data.id, name = data.name, state = "present", ioId = data.id))))
        val temp = data.copy(id = "temp", filesystems = listOf(StorageFilesystem("btrfs", listOf("/Storage/temp"), label = "Temp_Storage")))
        assertEquals("Temp_Storage", temp.displayName)
        assertEquals("General_Storage", mirror.displayName)
        assertEquals(data, mirror.members(listOf(data)).single())
        assertTrue(liveSpaces(listOf(mirror)).single().detail.contains("Btrfs RAID 1"))
    }

    @Test fun terminalJobsStayInLogsEvenWhenTrackedOrReloaded() {
        fun job(id: String, status: String) = ProvisionJob(id, id, "/mnt/$id", "validation",
            status, null, null, null, null, null)

        val previous = job("previous", "succeeded")
        val failure = job("failed", "failed")
        val queued = job("queued", "queued")
        val running = job("running", "running")
        val reports = ProvisionState(jobs = listOf(previous, queued, running, failure),
            trackedJobId = previous.id)
        assertEquals(queued, reports.progressJob())
        assertEquals(running, reports.copy(trackedJobId = running.id).progressJob())
        assertEquals(listOf(previous, failure), reports.finishedJobs())
        val after = reports.copy(jobs = listOf(previous, failure, running.copy(status = "succeeded")))
        assertNull(after.progressJob())
        assertNull(ProvisionState(jobs = after.jobs, fresh = true).progressJob())
        assertEquals(3, after.finishedJobs().size)
    }

    @Test fun actualRaidProfilesRemainVisibleEvenWhenRaidZeroHasOneDrive() {
        val plainBtrfs = data.copy(filesystems = listOf(StorageFilesystem(type = "btrfs",
            profile = "data single, metadata dup", label = "Plain disk")))
        val logical = StorageDevice(id = "logical", name = "dm-0", kind = "Logical")
        val stripe = array.copy(id = "stripe", raid = StorageRaid(level = "Btrfs RAID 0", health = "all present",
            members = listOf(StorageMember(deviceId = data.id, state = "present"))))
        val arrays = listOf(stripe, array.copy(raid = array.raid?.copy(level = "Btrfs RAID 1")),
            array.copy(id = "md10", raid = StorageRaid(level = "raid10")),
            array.copy(id = "md6", raid = StorageRaid(level = "raid6")))
        val inventory = listOf(plainBtrfs, logical) + arrays
        assertEquals(listOf(plainBtrfs), inventory.physicalDisks())
        assertEquals(arrays, inventory.detectedArrays())
        assertNull(stripe.arrayWarning())
        assertNull(arrays.last().arrayWarning())
        assertEquals("Degraded", arrays[1].arrayWarning())
    }
}
