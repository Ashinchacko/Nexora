package io.nexora.mock.raid.ui

import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageFilesystem
import io.nexora.mock.StorageHealth
import io.nexora.mock.StorageMember
import io.nexora.mock.StorageRaid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StorageCardPresentationTest {
    private val mounted = StorageFilesystem(type = "btrfs", label = "Photos", mounts = listOf("/mnt/photos"),
        totalBytes = 1000, usedBytes = 400, availableBytes = 560)
    private val drive = StorageDevice(id = "drive", model = "Example SSD", kind = "SSD", capacityBytes = 2000)

    @Test fun memberCardUsesActualArrayNameAndOmitsMemberUtilization() {
        val array = StorageDevice(id = "array", name = "btrfs-volume", kind = "Logical",
            filesystems = listOf(mounted), raid = StorageRaid(level = "Btrfs RAID 0",
                members = listOf(StorageMember(deviceId = drive.id))))
        val display = drive.copy(filesystems = listOf(mounted), health = StorageHealth(temperatureC = 34.0))
            .cardPresentation(listOf(drive, array))
        assertEquals("Example SSD", display.model)
        assertEquals(listOf("Photos · Btrfs RAID 0"), display.memberships)
        assertEquals(2000L, display.capacityBytes)
        assertEquals(34.0, display.temperatureC)
        assertNull(display.independentUsage)
        assertNull(display.independentCapacity)
    }

    @Test fun standaloneUsesMeasuredFilesystemCapacityAndConfiguredName() {
        val local = drive.copy(filesystems = listOf(mounted))
        val display = local.cardPresentation(listOf(local))
        assertEquals("Photos", display.location)
        assertEquals(StorageCardUsage(400, 1000, 560), display.independentUsage)
        assertEquals(StorageCapacity(400, 1000, 560), display.independentCapacity)
        assertEquals("System drive", local.copy(system = true).cardPresentation(listOf(local)).location)
        assertNull(drive.cardPresentation(listOf(drive)).independentUsage)
        assertNull(drive.cardPresentation(listOf(drive)).independentCapacity)
    }

    @Test fun onlyOneVerifiedBackingDriveCanInheritLogicalFilesystemUsage() {
        val logical = StorageDevice(id = "volume", kind = "Logical",
            childIds = listOf(drive.id), filesystems = listOf(mounted))
        assertEquals(StorageCardUsage(400, 1000, 560), drive.cardPresentation(listOf(drive, logical)).independentUsage)
        assertNull(drive.cardPresentation(listOf(drive, logical.copy(childIds = listOf(drive.id, "another")))).independentUsage)
    }
}
