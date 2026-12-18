package io.nexora.mock.telemetry

import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HistoryTest {
    private val end = Instant.parse("2030-01-01T12:00:00Z")
    private val start = end.minusSeconds(15)
    private val network = HistoryQuery(start, end, 5, listOf(Series.RX, Series.TX), "if-eth-a")
    private val cpu = HistoryQuery(start, end, 15, listOf(Series.CPU))

    @Test fun preservesExtremaAndUnits() {
        val result = parseHistory(fixture("history_cpu_extrema"), cpu)
        assertEquals(end, result.servedAt)
        assertEquals("fixture-boot-a", result.bootId)
        assertEquals("percent", Series.CPU.unit)
        assertEquals(Bucket(start, 3, 0.0, 51.0, 25.0, null), result.series.getValue(Series.CPU).single())
    }

    @Test fun gapDoesNotBecomeZero() {
        val result = parseHistory(fixture("history_network_with_gap"), network)
        val tx = result.series.getValue(Series.TX)
        assertEquals(listOf(start, start.plusSeconds(5), start.plusSeconds(10)), tx.map { it.start })
        assertEquals(listOf(5000.0, null, 0.0), tx.map { it.mean })
        assertEquals("no_observation", tx[1].reason)
        assertEquals("bytes_per_second", Series.TX.unit)
    }

    @Test fun rejectsSubstitutionAndCorruptBuckets() {
        fun reject(edit: (JSONObject) -> Unit) {
            val data = JSONObject(fixture("history_network_with_gap"))
            edit(data.getJSONArray("series").getJSONObject(0))
            assertThrows(IllegalArgumentException::class.java) { parseHistory(data.toString(), network) }
        }
        reject { it.put("unit", "percent") }
        reject { it.put("resource_id", "other") }
        reject { it.put("name", Series.TX.wire) }
        reject { it.getJSONArray("points").getJSONObject(1).put("mean", 0) }
        reject { it.getJSONArray("points").getJSONObject(1).put("bucket_start", start.toString()) }
        reject { it.getJSONArray("points").getJSONObject(0).put("max", 1) }
        reject { it.getJSONArray("points").getJSONObject(0).remove("min") }
    }

    @Test fun pathsAreBoundedAndEscaped() {
        assertEquals("/api/v1/metrics/history?from=$start&to=$end&step_seconds=15&series=cpu.utilization_percent",
            cpu.path(end))
        val query = HistoryQuery(start, end, 5, listOf(Series.READ), "a&b/c")
        assertTrue(query.path(end).endsWith("&resource_id=a%26b%2Fc"))
        assertThrows(IllegalArgumentException::class.java) { cpu.path(end.minusNanos(1)) }
        assertEquals(288, HistoryQuery(end.minusSeconds(86400), end, 300, listOf(Series.CPU)).buckets)
    }

    @Test fun rejectsMixedScopeDuplicateUnalignedOrExcessiveQueries() {
        val invalid = listOf<() -> HistoryQuery>(
            { HistoryQuery(start, end, 5, listOf(Series.CPU, Series.RX)) },
            { HistoryQuery(start, end, 5, listOf(Series.RX, Series.WRITE), "a") },
            { HistoryQuery(start, end, 5, listOf(Series.CPU, Series.CPU)) },
            { HistoryQuery(start, end, 5, listOf(Series.RX)) },
            { HistoryQuery(start.plusSeconds(1), end, 5, listOf(Series.CPU)) },
            { HistoryQuery(end.minusSeconds(5005), end, 5, listOf(Series.CPU)) },
            { HistoryQuery(end.minusSeconds(86700), end, 300, listOf(Series.CPU)) }
        )
        invalid.forEach { create -> assertThrows(IllegalArgumentException::class.java) { create() } }
    }
}
