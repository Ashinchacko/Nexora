package io.nexora.mock

import io.nexora.mock.monitoring.MonitorRange
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StorageMetricsTest {
    private val id = "abcd".repeat(8)
    @Test fun usageCountsFilesystemsOnceAndKeepsReservedSpaceSeparate() {
        val state = decodeStorage(JSONObject("""{"timestamp_ms":100000,"devices":[
            {"id":"$id","name":"disk","capacity_bytes":9000000000,"system":true,"filesystems":[
                {"type":"btrfs","mounts":["/","/home"],"total_bytes":7000,"used_bytes":2000,"available_bytes":4000},
                {"type":"vfat","mounts":["/boot"],"total_bytes":500,"used_bytes":100,"available_bytes":400},
                {"type":"ext4","mounts":[]}]}
        ]}"""))
        val d = state.devices.single()
        assertEquals(9000000000L, d.capacityBytes)
        assertEquals(7500L, d.fsTotal)
        assertEquals(2100L, d.fsUsed)
        assertEquals(4400L, d.fsAvailable)
        assertNull(d.health)
        assertNull(d.copy(filesystems = listOf(d.filesystems.last())).fsUsed)
        assertNull(d.copy(filesystems = listOf(StorageFilesystem(mounts = listOf("/")))).fsAvailable)
    }

    @Test fun raidAndMemberHistoryRequireMatchingIdentities() {
        val member = "1234".repeat(8)
        val state = decodeStorage(JSONObject("""{"timestamp_ms":100000,"devices":[
            {"id":"$id","name":"md1","raid":{"level":"raid6","configured":4,"active":3,
            "members":[{"slot":2,"state":"missing"},{"slot":3,"state":"active","io_id":"$member"}]}}
        ],"events":[{"timestamp_ms":80000,"device_id":"$id","message":"Array degraded"}]}"""))
        assertEquals(2, state.devices.single().raid?.members?.first()?.slot)
        assertEquals("Array degraded", state.events.single().message)
        assertTrue(state.hasPerformance(member))
        assertFalse(state.hasPerformance("/dev/md1"))
        val history = JSONObject("""{"timestamp_ms":100000,"id":"$member","samples":[
            {"timestamp_ms":97000,"read_bytes_per_second":null,"write_bytes_per_second":0}]}""")
        val sample = decodeStorageHistory(history, MonitorRange.Minute, member).single()
        assertNull(sample.read)
        assertEquals(0.0, sample.write)
        assertTrue(runCatching { decodeStorageHistory(history, MonitorRange.Minute, id) }.isFailure)
    }
}
