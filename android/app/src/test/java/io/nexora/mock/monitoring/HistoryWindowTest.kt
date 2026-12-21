package io.nexora.mock.monitoring

import androidx.compose.ui.graphics.Color
import io.nexora.mock.decodeHistory
import io.nexora.mock.historyWindow
import io.nexora.mock.design.TelemetryLine
import io.nexora.mock.design.TelemetryPoint
import io.nexora.mock.design.normalizeTelemetry
import io.nexora.mock.design.telemetryFraction
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HistoryWindowTest {
    private val start = Instant.parse("2026-12-20T16:33:30Z")

    @Test
    fun allRangesFillOnlyTheirActualTimelineWhenComplete() {
        for (range in MonitorRange.entries) {
            val end = start.plusSeconds(range.seconds)
            val points = (0..range.seconds * 1_000 step range.intervalMs).map { offset ->
                TelemetryPoint(start.plusMillis(offset), 15.0)
            }
            val metadata = HistoryWindow(start, end, start, range.intervalMs)
            val history = MonitorHistory(listOf(TelemetryLine("CPU", Color.White, points)), "%", 100.0,
                metadata.bounds, metadata)
            assertEquals(0f, telemetryFraction(points.first().at, start, end))
            assertEquals(1f, telemetryFraction(points.last().at, start, end))
            assertEquals(0.5f, telemetryFraction(start.plusSeconds(range.seconds / 2), start, end))
            assertNull(historyNotice(history, range))
        }
    }

    @Test
    fun dashboardPartialCoverageAndMissingBucketsAreNotStretched() {
        val range = MonitorRange.FifteenMinutes
        val end = start.plusSeconds(range.seconds)
        val metadata = HistoryWindow(start, end, end.minusSeconds(235), range.intervalMs)
        val recorded = (0L until 240L step 5).map {
            TelemetryPoint(end.minusSeconds(it), 0.0, sampleCount = 5)
        }.reversed()
        val history = MonitorHistory(listOf(TelemetryLine("CPU", Color.White, recorded)), "%", 100.0,
            metadata.bounds, metadata)
        assertEquals("Collecting history · 4 of 15 min available", historyNotice(history, range))
        assertTrue(telemetryFraction(recorded.first().at, start, end) > .70f)
        val early = TelemetryPoint(start.plusSeconds(5), 18.0)
        val afterOutage = TelemetryPoint(start.plusSeconds(15), 0.0, gapBefore = true)
        val isolated = TelemetryPoint(end, 21.0)
        val normalized = normalizeTelemetry(listOf(isolated, afterOutage, early, early.copy(value = 19.0)),
            metadata.bounds, maximumGapMs = 20_000)
        assertEquals(listOf(19.0, null, 0.0, null, 21.0), normalized.map { it.value })
        assertEquals(.5f, telemetryFraction(start, start, start))
    }

    @Test
    fun oneActualObservationCannotStandForFiveMinutesInA24HourGraph() {
        val range = MonitorRange.Day
        val end = start.plusSeconds(range.seconds)
        val metadata = HistoryWindow(start, end, end, range.intervalMs)
        val history = MonitorHistory(listOf(TelemetryLine("CPU", Color.White,
            listOf(TelemetryPoint(end, 0.0, sampleCount = 1)))), "%", 100.0, metadata.bounds, metadata)
        assertEquals("Collecting history · 1s of 24h available", historyNotice(history, range))
    }

    @Test
    fun labelsFollowThePhoneZoneAcrossMidnightAndPagingUsesWholeWindows() {
        val zone = ZoneId.of("Asia/Kolkata")
        val range = MonitorRange.Day
        val end = start.plusSeconds(range.seconds)
        val oldLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            assertEquals("20 Dec, 22:03", historyLabel(start, range, zone))
            assertEquals("21 Dec, 22:03", historyLabel(end, range, zone))
        } finally {
            Locale.setDefault(oldLocale)
        }
        assertEquals("22:03:30", historyLabel(end, MonitorRange.Minute, zone))
        for (period in MonitorRange.entries) {
            val live = end.plusSeconds(period.seconds)
            assertEquals(end, historyPageEnd(live, 1, period))
            assertEquals(end.minusSeconds(period.seconds), historyPageEnd(live, 2, period))
            assertNull(historyPageEnd(live, 0, period))
        }
        assertFalse(canPageBack(HistoryWindow(start, end, start, range.intervalMs)))
        assertTrue(canPageBack(HistoryWindow(start, end, start.minusSeconds(1), range.intervalMs)))
    }

    @Test
    fun wireHandlesOutOfOrderAndDuplicateSamplesAndKeepsExtrema() {
        val range = MonitorRange.Minute
        val end = start.plusSeconds(range.seconds)
        val data = JSONObject()
            .put("timestamp_ms", end.toEpochMilli())
            .put("window_start_ms", start.toEpochMilli()).put("window_end_ms", end.toEpochMilli())
            .put("earliest_timestamp_ms", start.minusSeconds(120).toEpochMilli())
            .put("interval_ms", 1_000)
        fun sample(at: Instant, value: Double) = JSONObject()
            .put("timestamp_ms", at.toEpochMilli()).put("utilization_percent", value)
        data.put("samples", JSONArray().put(sample(end, 12.0)).put(sample(start, 5.0))
            .put(sample(end, 19.0).put("gap_before", 1)
                .put("min_values", JSONArray().put(3.0)).put("max_values", JSONArray().put(95.0))
                .put("sample_counts", JSONArray().put(1))))
        val points = decodeHistory(data, range).second
        assertEquals(listOf(start, end), points.map { it.at })
        assertEquals(listOf(5.0, 19.0), points.map { it.usagePercent })
        val last = points.last()
        val plotted = last.extrema.point(last.at, last.usagePercent, 0)
        assertTrue(plotted.gapBefore)
        assertEquals(95.0, plotted.maximum)
        assertEquals(1L, plotted.sampleCount)
        assertEquals(start.minusSeconds(120), historyWindow(data, range).earliest)
    }
}
