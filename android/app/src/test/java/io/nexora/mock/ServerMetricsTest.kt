package io.nexora.mock

import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.MetricEndpoint
import io.nexora.mock.auth.Pairing
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerMetricsTest {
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
}
