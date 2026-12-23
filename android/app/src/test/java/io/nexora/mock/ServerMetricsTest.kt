package io.nexora.mock

import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.MetricEndpoint
import io.nexora.mock.auth.Pairing
import io.nexora.mock.monitoring.HistoryRequest
import io.nexora.mock.monitoring.HistoryWindow
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerMetricsTest {
    @Test
    fun manualRefreshQueuesBehindTheCurrentReadAndCoalescesDuplicateGestures() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var calls = 0
        var inFlight = 0
        var maxInFlight = 0
        val metric = MetricSession("session", Pairing.manual("https://100.79.120.231:8443", "AB01".repeat(16)),
            fetch = { endpoint, _, _, _ ->
                assertEquals(MetricEndpoint.Cpu, endpoint)
                calls++
                inFlight++
                maxInFlight = maxOf(maxInFlight, inFlight)
                if (calls == 1) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                inFlight--
                JSONObject("""{"timestamp_ms":1800000000000,"utilization_percent":20,"processor":{},"load_average":{}}""")
            }, now = { 1000L })
        val observer = launch { metric.observeCpu(flowOf(null to 3_000L)) }
        withTimeout(5_000) {
            firstStarted.await()
            val refresh = launch { metric.refresh(RefreshMetric.Cpu) }
            yield()
            val duplicate = launch { metric.refresh(RefreshMetric.Cpu) }
            duplicate.join()
            releaseFirst.complete(Unit)
            refresh.join()
        }
        observer.cancelAndJoin()
        assertEquals(2, calls)
        assertEquals(1, maxInFlight)
        assertEquals(20.0, metric.cpu.value.current?.usagePercent)
    }

    @Test
    fun slowServerWarmNavigationUsesCacheAndRefreshesOnlyTheTail() = runBlocking {
        val ranges = mutableListOf<MonitorRange?>()
        val start = 1_800_000_000_000L
        var clock = 0L
        var failed = false
        val metric = MetricSession("session", Pairing.manual("https://100.79.120.231:8443", "AB01".repeat(16)),
            fetch = { endpoint, range, _, _ ->
                assertEquals(MetricEndpoint.Cpu, endpoint)
                ranges += range
                delay(80)
                if (failed) throw ApiFailure(503, "Unavailable")
                val end = start + clock
                if (range == null) {
                    JSONObject("""{"timestamp_ms":$end,"utilization_percent":20,"processor":{},"load_average":{}}""")
                } else {
                    val first = if (range == MonitorRange.Minute) start else start - 3000
                    JSONObject("""{"timestamp_ms":$end,"samples":[
                        {"timestamp_ms":$first,"utilization_percent":20},
                        {"timestamp_ms":$end,"utilization_percent":${if (clock > 0) "null" else "20"}}
                    ]}""")
                }
            }, now = { clock })
        val requests = flowOf(MonitorRange.FifteenMinutes to 3_000L)
        val started = System.nanoTime()
        launch { metric.observeCpu(requests) }.let { first ->
            withTimeout(5000) { metric.cpu.first { it.history.size == 2 } }
            first.cancelAndJoin()
        }
        val coldMillis = (System.nanoTime() - started) / 1_000_000
        assertEquals(listOf(null, MonitorRange.FifteenMinutes), ranges)

        val revisited = System.nanoTime()
        repeat(10) {
            val observer = launch { metric.observeCpu(requests) }
            yield()
            assertEquals(2, metric.cpu.value.history.size)
            observer.cancelAndJoin()
        }
        val warmMillis = (System.nanoTime() - revisited) / 1_000_000
        assertEquals(2, ranges.size)
        println("80 ms fixture: cold history ${coldMillis}ms, ten warm route returns ${warmMillis}ms, zero warm requests")

        clock = 6_000
        launch { metric.observeCpu(requests) }.let { refresh ->
            withTimeout(5000) { metric.cpu.first { it.historyEnd?.toEpochMilli() == start + clock } }
            refresh.cancelAndJoin()
        }
        assertEquals(listOf(null, MonitorRange.Minute), ranges.takeLast(2))
        assertEquals(3, metric.cpu.value.history.size)
        assertNull(metric.cpu.value.history.last().usagePercent)

        clock = 12_000
        failed = true
        launch { metric.observeCpu(requests) }.let { refresh ->
            withTimeout(5000) { metric.cpu.first { it.error != null } }
            refresh.cancelAndJoin()
        }
        assertEquals(3, metric.cpu.value.history.size)
        assertFalse(metric.cpu.value.loading)
        assertEquals(20.0, metric.cpu.value.current?.usagePercent)
    }

    @Test
    fun historiesRequireOverlapAndRebaseBeforeTheCacheCanGrow() {
        val samples = List(420) { CpuSample(Instant.ofEpochSecond(it.toLong() * 3), 0.0) }
        val last = samples.last().at
        val good = MetricHistory(last.plusSeconds(3), listOf(samples.last(), CpuSample(last.plusSeconds(3), null)))
        val prior = MetricHistory(last, samples)
        assertNull(appendHistory(prior, good, MonitorRange.Day, CpuSample::at))
        val noOverlap = good.copy(points = good.points.drop(1))
        assertNull(appendHistory(prior, noOverlap, MonitorRange.Day, CpuSample::at))
        val clipped = requireNotNull(appendHistory(prior, good, MonitorRange.Minute, CpuSample::at))
        assertEquals(21, clipped.points.size)
        assertNull(clipped.points.last().usagePercent)
    }

    @Test
    fun rapidSwitchDiscardsTheLateResponseAndRequestsExactHistoricalWindow() = runBlocking {
        val staleStarted = CompletableDeferred<Unit>()
        val releaseStale = CompletableDeferred<Unit>()
        val now = Instant.ofEpochMilli(1_800_000_000_000)
        val minute = HistoryRequest(MonitorRange.Minute)
        val day = HistoryRequest(MonitorRange.Day, now.minusSeconds(MonitorRange.Day.seconds))
        val requests = MutableStateFlow<Pair<HistoryRequest?, Long>>(minute to 3_000L)
        val checked = mutableListOf<HistoryRequest>()
        val metric = MetricSession("session", Pairing.manual("https://100.79.120.231:8443", "AB01".repeat(16)),
            fetch = { _, _, _, _ ->
                JSONObject("""{"timestamp_ms":${now.toEpochMilli()},"processor":{},"load_average":{}}""")
            }, fetchHistory = { _, window, _, _, _ ->
                checked += window
                if (window == minute) withContext(NonCancellable) {
                    staleStarted.complete(Unit)
                    releaseStale.await()
                }
                val end = window.end ?: now
                JSONObject("""{"timestamp_ms":${end.toEpochMilli()},
                    "window_start_ms":${end.minusSeconds(window.range.seconds).toEpochMilli()},
                    "window_end_ms":${end.toEpochMilli()},"interval_ms":${window.range.intervalMs},
                    "samples":[{"timestamp_ms":${end.toEpochMilli()},
                    "utilization_percent":${if (window == minute) 99 else 12}}]}""")
            })
        val job = launch { metric.observeCpuWindow(requests) }
        try {
            withTimeout(5_000) {
                staleStarted.await()
                requests.value = day to 3_000L
                yield()
                releaseStale.complete(Unit)
                val result = metric.cpu.first { it.history.isNotEmpty() }
                assertEquals(day, result.historyRequest)
                assertEquals(day.start, result.historyWindow?.start)
                assertEquals(day.end, result.historyEnd)
                assertEquals(12.0, result.history.single().usagePercent)
            }
        } finally {
            releaseStale.complete(Unit)
            job.cancelAndJoin()
        }
        assertEquals(listOf(minute, day), checked)
    }

    @Test
    fun sameResolutionTailRevisesBucketsWithoutKeepingStaleAverages() {
        val end = Instant.ofEpochMilli(1_800_000_000_000)
        val first = end.minusSeconds(600)
        val context = CpuSample(end.minusSeconds(15), 33.0, extrema = MetricExtrema(gapBefore = 1))
        val previous = MetricHistory(end, listOf(CpuSample(first, 19.0), context, CpuSample(end, 20.0)),
            HistoryWindow(end.minusSeconds(900), end, first, 5_000))
        val next = end.plusSeconds(6)
        val replace = CpuSample(end, 15.0)
        val appended = CpuSample(next, null)
        val tail = MetricHistory(next, listOf(context.copy(extrema = MetricExtrema()), replace, appended),
            HistoryWindow(next.minusSeconds(900), next, first, 5_000))
        val merged = requireNotNull(mergeHistory(previous, tail, end.minusSeconds(10), CpuSample::at))
        assertEquals(next, merged.end)
        assertEquals(listOf(previous.points.first(), context, replace, appended), merged.points)
        assertNull(mergeHistory(previous, tail.copy(window = tail.window?.copy(intervalMs = 2_000)),
            end.minusSeconds(10), CpuSample::at))
    }
}
