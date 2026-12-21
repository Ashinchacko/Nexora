package io.nexora.mock.monitoring

import androidx.compose.ui.graphics.Color
import io.nexora.mock.MemoryReading
import io.nexora.mock.MemorySample
import io.nexora.mock.MemoryUiState
import io.nexora.mock.design.formatBytes
import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryPresentationTest {
    private val mib = 1L shl 20
    private val gib = 1L shl 30
    private val tib = 1L shl 40
    private val end = Instant.parse("2026-12-19T12:00:00.500Z")
    private val reading = MemoryReading(
        at = end, totalBytes = 8 * gib, usedBytes = 4 * gib, availableBytes = 4 * gib,
        freeBytes = gib, pageCacheBytes = 3 * gib, buffersBytes = 256 * mib,
        applicationsKernelBytes = 4 * gib - 256 * mib, swapTotalBytes = 512 * mib,
        swapUsedBytes = 128 * mib, swapFreeBytes = 384 * mib, usagePercent = 50.0,
    )

    @Test fun breakdownUsesDistinctServerFieldsAndPreservesExistingRows() {
        val state = MemoryUiState(current = reading, loading = false)
        val rows = state.breakdown().toMap()
        assertEquals(listOf("Installed", "Applications / kernel", "Free", "Page cache", "Buffers",
            "Swap used", "Swap capacity"), rows.keys.toList())
        assertEquals(formatBytes(reading.applicationsKernelBytes), rows["Applications / kernel"])
        assertEquals(formatBytes(gib), rows["Free"])
        assertEquals(formatBytes(3 * gib), rows["Page cache"])
        assertEquals(formatBytes(256 * mib), rows["Buffers"])
        assertEquals(formatBytes(384 * mib), state.swapAllocation().toMap()["Remaining"])
        assertEquals(percent(50.0), state.usageLabel(MonitorResource.Ram))
        assertEquals(percent(25.0), state.usageLabel(MonitorResource.Swap))
    }

    @Test fun zeroSwapIsAReadingAndUnreportedValuesStayUnavailable() {
        val noSwap = reading.copy(swapTotalBytes = 0, swapUsedBytes = 0, swapFreeBytes = 0)
        val state = MemoryUiState(current = noSwap, historyEnd = end,
            history = listOf(MemorySample(end, gib, 0)), loading = false)
        assertEquals(percent(0.0), state.usageLabel(MonitorResource.Swap))
        val chart = state.monitorHistory(MonitorResource.Swap, MonitorRange.Minute, Color.White)
        assertEquals(100.0, chart.maximum)
        assertEquals(0.0, chart.lines.single().points.single().value)
        assertEquals("Unavailable", state.copy(current = noSwap.copy(swapUsedBytes = null)).usageLabel(MonitorResource.Swap))
        assertTrue(MemoryUiState().breakdown().all { it.second == "Loading…" })
        assertTrue(MemoryUiState(loading = false).swapAllocation().all { it.second == "Unavailable" })
    }

    @Test fun chartsUseSamplePercentagesAndIndependentGaps() {
        val state = MemoryUiState(current = reading, historyEnd = end, history = listOf(
            MemorySample(end.minusSeconds(61), 2 * gib, 3 * gib),
            MemorySample(end.minusSeconds(60), gib, null),
            MemorySample(end.minusSeconds(3), null, 0),
            MemorySample(end, 4 * gib, 128 * mib, usagePercent = 60.0, swapUsagePercent = 31.0, hasPercentages = true),
        ), loading = false)
        fun chart(resource: MonitorResource, input: MemoryUiState = state) =
            input.monitorHistory(resource, MonitorRange.Minute, Color.White)
        val ram = chart(MonitorResource.Ram)
        assertEquals("%", ram.unit)
        assertEquals(100.0, ram.maximum)
        assertEquals(end.minusSeconds(60)..end, ram.window)
        assertEquals(listOf(12.5, null, 60.0), ram.lines.single().points.map { it.value })
        val swap = chart(MonitorResource.Swap)
        assertEquals("%", swap.unit)
        assertEquals(100.0, swap.maximum)
        assertEquals(listOf(null, 0.0, 31.0), swap.lines.single().points.map { it.value })
        val large = chart(MonitorResource.Ram, state.copy(current = reading.copy(totalBytes = 2 * tib)))
        assertEquals("%", large.unit)
        assertEquals(100.0, large.maximum)
        assertEquals(60.0, large.lines.single().points.last().value)
    }

    @Test fun labelsFollowPhoneZoneChangesAndDaylightSavingTransitions() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
            assertEquals("17:30:00", clockLabel.format(end))
            assertTrue(stampLabel.format(end).contains("17:30:00"))
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val before = Instant.parse("2026-03-08T06:59:59Z")
            assertEquals("01:59:59", clockLabel.format(before))
            assertEquals("03:00:00", clockLabel.format(before.plusSeconds(1)))
            assertTrue(stampLabel.format(before.plusSeconds(1)).contains("03:00:00"))
        } finally {
            TimeZone.setDefault(original)
        }
    }
}
