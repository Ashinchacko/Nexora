package io.nexora.mock

import io.nexora.mock.monitoring.MonitorRange
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageMetricsTest {
    @Test
    fun preservesZeroUsageReservedCapacityAndUnavailableMeasurements() {
        val snapshot = decodeStorage(JSONObject("""
            {"timestamp_ms":100000,"arrays":[],"devices":[
              {"id":"disk_a","capacity_bytes":2048,"filesystem_total_bytes":1000,
               "used_bytes":0,"available_bytes":800,"read_bytes_per_second":0,
               "filesystems":[{"id":"fs_a","type":"ext4","mount_points":["/data","/bind"],
                  "total_bytes":1000,"used_bytes":0,"available_bytes":800}]},
              {"id":"disk_b","capacity_bytes":4096,"used_bytes":null}
            ]}
        """.trimIndent()))
        assertTrue(snapshot.arrays.isEmpty())
        val mounted = requireNotNull(snapshot.device("disk_a"))
        assertEquals(0L, mounted.usedBytes)
        assertEquals(2048L, mounted.capacityBytes)
        assertEquals(800L, mounted.availableBytes)
        assertEquals(0.0, mounted.readBytesPerSecond)
        assertNull(mounted.writeBytesPerSecond)
        assertEquals(listOf("/data", "/bind"), mounted.filesystems.single().mountPoints)
        assertNull(snapshot.device("disk_b")?.usedBytes)
        assertNull(snapshot.device("disk_c"))
    }

    @Test
    fun rejectsAmbiguousInventoryAndInconsistentCapacity() {
        for (device in listOf(
            """{"id":"array_a"}""",
            """{"id":"../disk"}""",
            """{"id":"disk_a","filesystem_total_bytes":100,"used_bytes":90,"available_bytes":20}""",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                decodeStorage(JSONObject("""
                    {"timestamp_ms":100000,"devices":[$device],"arrays":[{"id":"array_a"}]}
                """.trimIndent()))
            }
        }
    }

    @Test
    fun historyPreservesGapsAndRejectsAnotherDevicesResponse() {
        val history = JSONObject("""
            {"id":"disk_a","timestamp_ms":100000,"samples":[
              {"timestamp_ms":94000,"read_bytes_per_second":1000,"write_bytes_per_second":0},
              {"timestamp_ms":97000,"read_bytes_per_second":null,"write_bytes_per_second":null}
            ]}
        """.trimIndent())
        val samples = decodeStorageHistory(history, "disk_a", MonitorRange.Minute).samples
        assertEquals(listOf(94000L, 97000L), samples.map { it.timestampMs })
        assertEquals(0.0, samples.first().writeBytesPerSecond)
        assertNull(samples.last().readBytesPerSecond)
        assertThrows(IllegalArgumentException::class.java) {
            decodeStorageHistory(history, "disk_b", MonitorRange.Minute)
        }
    }
}
