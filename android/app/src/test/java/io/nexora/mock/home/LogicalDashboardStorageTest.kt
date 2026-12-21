package io.nexora.mock.home

import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageFilesystem
import io.nexora.mock.StorageMember
import io.nexora.mock.StorageRaid
import io.nexora.mock.raid.ui.presentationName
import io.nexora.mock.raid.ui.statusLabel
import org.junit.Assert.assertEquals
import org.junit.Test

class LogicalDashboardStorageTest {
    @Test fun showsMountedLocationsAndArraysWithoutDuplicatingMembers() {
        val root = StorageDevice(
            id = "root", name = "nvme0n1", model = "Example NVMe", system = true,
            filesystems = listOf(StorageFilesystem(mounts = listOf("/", "/home"), totalBytes = 1000, usedBytes = 100)),
        )
        val array = StorageDevice(
            id = "general", name = "btrfs-pool-general",
            raid = StorageRaid(members = listOf(StorageMember(deviceId = "first"), StorageMember(deviceId = "second"))),
            filesystems = listOf(StorageFilesystem(mounts = listOf("/Storage/General"), totalBytes = 2000,
                usedBytes = 200, label = "Photo Archive")),
        )
        val temporary = StorageDevice(id = "temp", filesystems = listOf(
            StorageFilesystem(mounts = listOf("/mnt/Scratch"), totalBytes = 3000, usedBytes = 300),
        ))
        val physicalMember = StorageDevice(id = "first", model = "Physical HDD", filesystems = array.filesystems)
        val unmounted = StorageDevice(id = "new", model = "Uninitialized SSD", capacityBytes = 4000)
        val spaces = dashboardLogicalSpaces(listOf(array, temporary, physicalMember, unmounted, root))

        assertEquals(listOf("Example NVMe", "Photo Archive", "Scratch"), spaces.map(Space::name))
        assertEquals(listOf(1000L, 2000L, 3000L), spaces.map(Space::total))
        assertEquals(listOf(100L, 200L, 300L), spaces.map(Space::used))
    }

    @Test fun logicalSystemStorageUsesVerifiedBackingModelAndMissingHealthStaysUnknown() {
        val drive = StorageDevice(id = "physical", model = "Example SATA")
        val root = StorageDevice(id = "logical", name = "dm-0", kind = "Logical", childIds = listOf(drive.id),
            filesystems = listOf(StorageFilesystem(mounts = listOf("/"), label = "Live root")))
        assertEquals("Example SATA", root.presentationName(listOf(drive, root)))
        assertEquals("Live root", root.presentationName(listOf(root)))
        assertEquals("Health unknown", drive.statusLabel)
    }
}
