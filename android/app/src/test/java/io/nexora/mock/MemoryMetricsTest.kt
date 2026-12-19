package io.nexora.mock

import io.nexora.mock.monitoring.MonitorRange
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MemoryMetricsTest {
    @Test fun bytesStayExactAndZeroSwapIsAvailable() {
        val data = JSONObject("""{"timestamp_ms":1800000000000,"total_bytes":8589934592,
            "available_bytes":2147483648,"used_bytes":6442450944,"usage_percent":75,
            "swap":{"total_bytes":0,"free_bytes":0,"used_bytes":0}}""")
        val reading = decodeMemory(data)
        assertEquals(6442450944L, reading.usedBytes)
        assertEquals(0L, reading.swapUsedBytes)
        assertNull(reading.freeBytes)
        for (wrong in listOf(-1, 1, 1.5)) {
            assertTrue(runCatching { decodeMemory(data.put("used_bytes", wrong)) }.isFailure)
        }
    }

    @Test fun recordedGapsRemainIndependentForEveryRange() {
        val data = JSONObject("""{"timestamp_ms":1800000000000,"samples":[
            {"timestamp_ms":1799999997000,"used_bytes":null,"swap_used_bytes":0},
            {"timestamp_ms":1800000000000,"used_bytes":6442450944,"swap_used_bytes":null}]}""")
        for (range in MonitorRange.entries) {
            val (end, points) = decodeMemoryHistory(data, range)
            assertEquals(end.minusSeconds(3), points.first().at)
            assertNull(points.first().usedBytes)
            assertEquals(0L, points.first().swapUsedBytes)
            assertEquals(6442450944L, points.last().usedBytes)
            assertNull(points.last().swapUsedBytes)
        }
    }
}
