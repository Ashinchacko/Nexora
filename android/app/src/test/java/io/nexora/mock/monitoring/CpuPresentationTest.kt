package io.nexora.mock.monitoring

import androidx.compose.ui.graphics.Color
import io.nexora.mock.CpuReading
import io.nexora.mock.CpuSample
import io.nexora.mock.CpuUiState
import io.nexora.mock.design.nearestAtMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class CpuPresentationTest {
    private val end = Instant.parse("2026-12-19T12:00:00.500Z")

    @Test fun historyClipsToEachServerWindowWithoutFillingMissingTime() {
        for (range in MonitorRange.entries) {
            val start = end.minusSeconds(range.seconds)
            val state = CpuUiState(historyEnd = end, history = listOf(
                CpuSample(start.minusMillis(1), 99.0),
                CpuSample(start, 0.0, 46.0),
                CpuSample(end.minusSeconds(3), null, null),
                CpuSample(end, 100.0, null),
                CpuSample(end.plusMillis(1), 99.0),
            ))
            val cpu = state.sensorLine(MonitorResource.Cpu, range, Color.White)
            val temperature = state.sensorLine(MonitorResource.Temperature, range, Color.White)
            assertEquals(start..end, state.window(range))
            assertEquals(listOf(start, end.minusSeconds(3), end), cpu.points.map { it.at })
            assertEquals(listOf(0.0, null, 100.0), cpu.points.map { it.value })
            assertEquals(listOf(46.0, null, null), temperature.points.map { it.value })
        }
    }

    @Test fun shortHistoryPreservesPreciseTimestampsAndSelectableGaps() {
        val samples = listOf(CpuSample(end.minusMillis(200), 5.0), CpuSample(end.minusMillis(100), null), CpuSample(end, 8.0))
        val state = CpuUiState(historyEnd = end, history = samples)
        val points = state.sensorLine(MonitorResource.Cpu, MonitorRange.Day, Color.White).points
        assertEquals(end.minusSeconds(86_400), state.window(MonitorRange.Day)?.start)
        assertEquals(samples.map { it.at }, points.map { it.at })
        points.forEachIndexed { i, point -> assertEquals(i, nearestAtMillis(points, point.at.toEpochMilli())) }
        assertEquals(1, nearestAtMillis(points, end.minusMillis(90).toEpochMilli()))
    }

    @Test fun absentCpuNeverInventsInventoryOrObservations() {
        val loading = CpuUiState()
        val missing = CpuUiState(loading = false, error = "CPU readings unavailable")
        assertTrue(loading.processorDetails().all { it.second == "Loading…" })
        assertTrue(missing.processorDetails().all { it.second == "Unavailable" })
        assertTrue(missing.sensorLine(MonitorResource.Cpu, MonitorRange.Minute, Color.White).points.isEmpty())
    }

    @Test fun processorDetailsExcludeLoadAverageEvenWhenReported() {
        val state = CpuUiState(loading = false, current = CpuReading(
            at = end, usagePercent = 0.0, temperatureC = null, model = "Test CPU",
            cores = null, threads = 2, inventoryMhz = null, frequencyMhz = null,
            loadAverage = listOf(0.0, 1.25, 12.0), perCpu = mapOf(3 to null, 8 to 0.0),
        ))
        val details = state.processorDetails().toMap()
        assertEquals(setOf("Model", "Topology", "Inventory clock", "Current frequency"), details.keys)
        assertEquals("Test CPU", details["Model"])
        assertEquals("2 threads", details["Topology"])
        assertEquals("2T", state.topology(compact = true))
        assertEquals("Unavailable", details["Inventory clock"])
        assertEquals("Unavailable", details["Current frequency"])
    }
}
