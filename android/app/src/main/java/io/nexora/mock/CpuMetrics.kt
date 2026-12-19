package io.nexora.mock

import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal data class CpuReading(
    val at: Instant, val usagePercent: Double?, val temperatureC: Double?,
    val model: String?, val cores: Int?, val threads: Int?,
    val inventoryMhz: Double?, val frequencyMhz: Double?,
    val loadAverage: List<Double>?, val perCpu: Map<Int, Double?>,
)

internal data class CpuSample(val at: Instant, val usagePercent: Double?, val temperatureC: Double? = null)

internal data class CpuUiState(
    val current: CpuReading? = null,
    val history: List<CpuSample> = emptyList(),
    val historyEnd: Instant? = null,
    val loading: Boolean = true,
    val error: String? = null,
)

private fun JSONObject.measurement(key: String): Double? {
    if (isNull(key)) return null
    return (get(key) as Number).toDouble().also { require(it.isFinite()) }
}

private fun JSONObject.usage() = measurement("utilization_percent")?.also { require(it in 0.0..100.0) }
private fun JSONObject.temperature() = measurement("package_temperature_celsius")?.takeUnless { it == 0.0 }
private fun JSONObject.timestamp() = Instant.ofEpochMilli(getLong("timestamp_ms").also { require(it > 0) })
private fun JSONObject.count(key: String) = if (isNull(key)) null else getInt(key).also { require(it > 0) }

internal fun decodeCpu(data: JSONObject): CpuReading {
    val processor = data.getJSONObject("processor")
    val loads = data.getJSONObject("load_average")
    val values = listOf("1m", "5m", "15m").mapNotNull { loads.measurement(it) }
    val threads = data.optJSONArray("threads")
    val utilization = sortedMapOf<Int, Double?>()
    for (index in 0 until (threads?.length() ?: 0)) {
        val cpu = requireNotNull(threads).getJSONObject(index)
        val id = cpu.getInt("id")
        require(id >= 0 && id !in utilization)
        utilization[id] = cpu.usage()
    }
    val logical = processor.count("logical_threads")
    require(logical == null || logical == utilization.size)
    return CpuReading(
        data.timestamp(), data.usage(), data.temperature(),
        (processor.opt("model") as? String)?.takeIf { it.isNotBlank() },
        processor.count("physical_cores"), logical,
        processor.measurement("base_frequency_mhz")?.takeIf { it > 0 },
        processor.measurement("current_frequency_mhz")?.takeIf { it > 0 },
        values.takeIf { it.size == 3 && it.all { n -> n >= 0 } }, utilization,
    )
}

internal fun decodeHistory(data: JSONObject, range: MonitorRange): Pair<Instant, List<CpuSample>> {
    val end = data.timestamp()
    val points = data.getJSONArray("samples")
    val start = end.minusSeconds(range.seconds)
    var previous: Instant? = null
    return end to List(points.length()) { index ->
        val item = points.getJSONObject(index)
        val at = item.timestamp()
        require(at in start..end && (previous == null || at > previous))
        previous = at
        CpuSample(at, item.usage(), item.temperature())
    }
}

/** One foreground collector in the authenticated shell, shared across CPU destinations. */
internal class CpuMetrics(private val auth: PairedAuthRepository) {
    private val mutable = MutableStateFlow(CpuUiState())
    val state = mutable.asStateFlow()

    suspend fun observe(sessionId: String, ranges: Flow<MonitorRange?>) {
        try {
            ranges.collectLatest { range ->
                // Keep the current tile steady across range changes. Never reuse another range’s graph.
                mutable.value = CpuUiState(current = mutable.value.current)
                while (true) {
                    try {
                        val current = decodeCpu(auth.cpuRequest(sessionId))
                        currentCoroutineContext().ensureActive()
                        val history = range?.let { decodeHistory(auth.cpuRequest(sessionId, it), it) }
                        currentCoroutineContext().ensureActive()
                        if (!auth.hasCurrentAccess()) return@collectLatest
                        mutable.value = CpuUiState(current, history?.second.orEmpty(), history?.first, loading = false)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        val message = when ((failure as? ApiFailure)?.status) {
                            404 -> "CPU monitoring requires an updated Nexora server."
                            503 -> "CPU readings unavailable"
                            else -> "CPU readings unavailable · Retrying"
                        }
                        mutable.value = CpuUiState(loading = false, error = message)
                    }
                    delay(3_000)
                }
            }
        } finally {
            mutable.value = CpuUiState()
        }
    }
}
