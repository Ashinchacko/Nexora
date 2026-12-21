package io.nexora.mock.raid.ui

import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageMember
import io.nexora.mock.StorageRaid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StorageCapacityPresentationTest {
    @Test fun rawArrayCapacityCountsEachPhysicalDriveOnce() {
        val first = StorageDevice(id = "first", kind = "SSD", capacityBytes = 1_000)
        val second = StorageDevice(id = "second", kind = "HDD", capacityBytes = 2_000)
        val devices = listOf(first, second)
        val members = listOf(
            StorageMember(deviceId = first.id, ioId = "partition-one", capacityBytes = 200),
            StorageMember(deviceId = first.id, ioId = "partition-two", capacityBytes = 300),
            StorageMember(deviceId = second.id, ioId = "partition-three", capacityBytes = 400),
        )
        val array = StorageDevice(raid = StorageRaid(configured = 3, members = members))

        assertEquals(3_000L, array.rawMemberCapacity(devices))
        assertNull(array.rawMemberCapacity(listOf(first)))
        assertNull(array.copy(raid = array.raid?.copy(failed = 1)).rawMemberCapacity(devices))
        assertNull(array.rawMemberCapacity(listOf(first.copy(capacityBytes = Long.MAX_VALUE), second)))
    }
}
