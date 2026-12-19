package io.nexora.mock

import io.nexora.mock.monitoring.MonitorRange
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CpuMetricsTest {
    private val snapshot = """{"timestamp_ms":1760000000000,"utilization_percent":0.0,
        "package_temperature_celsius":null,"processor":{"model":"CPU","physical_cores":1,
        "logical_threads":2,"base_frequency_mhz":null,"current_frequency_mhz":1725.0},
        "load_average":{"1m":0,"5m":2.3,"15m":0.5},"threads":[
        {"id":9,"utilization_percent":null},{"id":2,"utilization_percent":0}]}"""

    @Test fun sparseIdsAndMissingSensorsRemainDistinctFromZero() {
        val cpu = decodeCpu(JSONObject(snapshot))
        assertEquals(0.0, cpu.usagePercent)
        assertNull(cpu.temperatureC)
        assertNull(cpu.inventoryMhz)
        assertEquals(listOf(2, 9), cpu.perCpu.keys.toList())
        assertNull(cpu.perCpu[9])
        assertEquals(0.0, cpu.perCpu[2])
        assertEquals(listOf(0.0, 2.3, 0.5), cpu.loadAverage)
        assertTrue(runCatching { decodeCpu(JSONObject(snapshot).put("utilization_percent", 101)) }.isFailure)
    }

    @Test fun serverClockAndGapsAreAuthoritative() {
        val data = JSONObject("""{"timestamp_ms":1760000000000,"samples":[
            {"timestamp_ms":1759999997000,"utilization_percent":null},
            {"timestamp_ms":1760000000000,"utilization_percent":0.0}]}""")
        for (range in MonitorRange.entries) {
            val (end, history) = decodeHistory(data, range)
            assertEquals(end, history.last().at)
            assertNull(history.first().usagePercent)
            assertEquals(0.0, history.last().usagePercent)
        }
        data.put("timestamp_ms", 1760000090000L)
        assertTrue(runCatching { decodeHistory(data, MonitorRange.Minute) }.isFailure)
    }
}
