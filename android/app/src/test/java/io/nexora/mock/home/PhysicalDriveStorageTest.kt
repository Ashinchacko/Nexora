package io.nexora.mock.home

import io.nexora.mock.demo.InMemoryDemoRepository
import org.junit.Assert.*
import org.junit.Test

class PhysicalDriveStorageTest {
    @Test fun physicalDrivesOnlyAndLegacySelection() {
        val state = InMemoryDemoRepository().state.value
        val spaces = storageSpaces(state)
        assertEquals(state.drives.map { it.id }, spaces.map { it.id })
        assertEquals(spaces.first(), selectedStorageSpace(state, spaces, "missing"))
        val filesystem = state.filesystems.first { it.partitionId != null }
        val driveId = state.partitions.first { it.id == filesystem.partitionId }.driveId
        assertEquals(driveId, selectedStorageSpace(state, spaces, filesystem.id)?.id)
        val archive = spaces.single { it.id == "sdc" }
        assertNull(archive.used)
        assertNull(archive.available)
        assertEquals(archive.total, archive.unallocated + archive.unmeasured)
    }
    @Test fun partialMeasurementsAndZeroAreNotMistakenForCompleteTotals() {
        val original = InMemoryDemoRepository().state.value
        val disk = original.drives.first().copy(capacityBytes = 100)
        val state = original.copy(drives = listOf(disk),
            partitions = listOf(io.nexora.mock.demo.Partition("p1", disk.id, 40, "one"), io.nexora.mock.demo.Partition("p2", disk.id, 40, "two")),
            filesystems = listOf(io.nexora.mock.demo.Filesystem("f1", "p1", "ext4", 40, 0, 40)))
        val space = storageSpaces(state).single()
        assertEquals(0L, space.used)
        assertEquals(40L, space.available)
        assertEquals(20L, space.unallocated)
        assertEquals(40L, space.unmeasured)
        assertFalse(space.usedComplete)
        assertFalse(space.availableComplete)
    }
}
