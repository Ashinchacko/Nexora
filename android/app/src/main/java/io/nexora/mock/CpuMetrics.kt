package io.nexora.mock

import io.nexora.mock.design.TelemetryPoint
import io.nexora.mock.monitoring.HistoryRequest
import io.nexora.mock.monitoring.HistoryWindow
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import org.json.JSONObject

internal data class CpuReading(
    val at: Instant, val usagePercent: Double?, val temperatureC: Double?,
    val model: String?, val cores: Int?, val threads: Int?,
    val inventoryMhz: Double?, val frequencyMhz: Double?,
    val loadAverage: List<Double>?, val perCpu: Map<Int, Double?>,
    val temperatureSource: String? = null,
    val thermalSensors: Map<String, Double> = emptyMap(),
)

internal data class CpuSample(
    val at: Instant, val usagePercent: Double?, val temperatureC: Double? = null,
    val extrema: MetricExtrema = MetricExtrema(),
)

internal data class CpuUiState(
    val current: CpuReading? = null,
    val history: List<CpuSample> = emptyList(),
    val historyEnd: Instant? = null,
    val loading: Boolean = true,
    val error: String? = null,
    val historyWindow: HistoryWindow? = null,
    val historyRequest: HistoryRequest? = null,
)

internal fun JSONObject.measurement(key: String): Double? {
    if (isNull(key)) return null
    return (get(key) as Number).toDouble().also { require(it.isFinite()) }
}

private fun JSONObject.usage() = measurement("utilization_percent")?.also { require(it in 0.0..100.0) }
private fun JSONObject.temperature() =
    (measurement("temperature_celsius") ?: measurement("package_temperature_celsius"))?.takeUnless { it == 0.0 }
internal fun JSONObject.timestamp() = Instant.ofEpochMilli(getLong("timestamp_ms").also { require(it > 0) })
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
    val sensors = data.optJSONObject("thermal_sensors")
    val readings = sensors?.let { source ->
        source.keys().asSequence().take(64).mapNotNull { label ->
            source.optDouble(label).takeIf { it.isFinite() && it in -50.0..150.0 && it != 0.0 }
                ?.let { label.take(96) to it }
        }.toMap()
    }.orEmpty()
    return CpuReading(
        data.timestamp(), data.usage(), data.temperature(),
        (processor.opt("model") as? String)?.takeIf { it.isNotBlank() },
        processor.count("physical_cores"), logical,
        processor.measurement("base_frequency_mhz")?.takeIf { it > 0 },
        processor.measurement("current_frequency_mhz")?.takeIf { it > 0 },
        values.takeIf { it.size == 3 && it.all { n -> n >= 0 } }, utilization,
        data.optString("temperature_source").takeIf { it in setOf("package", "core", "thermal_zone") },
        readings,
    )
}

internal fun decodeHistory(data: JSONObject, range: MonitorRange) =
    recordedHistory(data, range) { at, item -> CpuSample(at, item.usage(), item.temperature(), item.extrema()) }

internal data class MetricExtrema(
    val gapBefore: Int = 0,
    val minimums: List<Double?> = emptyList(),
    val maximums: List<Double?> = emptyList(),
    val sampleCounts: List<Long?> = emptyList(),
) {
    fun point(at: Instant, value: Double?, lane: Int, divisor: Double = 1.0): TelemetryPoint =
        TelemetryPoint(at, value?.div(divisor), minimums.getOrNull(lane)?.div(divisor),
            maximums.getOrNull(lane)?.div(divisor), (gapBefore and (1 shl lane)) != 0, sampleCounts.getOrNull(lane))
}

internal fun JSONObject.extrema(): MetricExtrema {
    fun values(key: String): List<Double?> {
        val array = optJSONArray(key) ?: return emptyList()
        require(array.length() <= 4)
        return List(array.length()) { index -> (array.opt(index) as? Number)?.toDouble()?.takeIf(Double::isFinite) }
    }
    val counts = optJSONArray("sample_counts")
    require(counts == null || counts.length() <= 4)
    return MetricExtrema(optInt("gap_before"), values("min_values"), values("max_values"),
        List(counts?.length() ?: 0) { index ->
            (counts?.opt(index) as? Number)?.toLong()?.also { require(it in 0..300) }
        })
}

internal fun historyWindow(data: JSONObject, range: MonitorRange): HistoryWindow {
    fun time(key: String) = if (data.isNull(key)) null else Instant.ofEpochMilli(data.getLong(key)).also {
        require(it.toEpochMilli() > 0)
    }
    val end = time("window_end_ms") ?: data.timestamp()
    val start = time("window_start_ms") ?: end.minusSeconds(range.seconds)
    require(start == end.minusSeconds(range.seconds))
    val interval = data.optLong("interval_ms", 0)
    require(interval in 0..300_000)
    return HistoryWindow(start, end, time("earliest_timestamp_ms"), interval.takeIf { it > 0 } ?: 3_000L)
}

internal fun <T> recordedHistory(
    data: JSONObject, range: MonitorRange, decode: (Instant, JSONObject) -> T,
): Pair<Instant, List<T>> {
    val window = historyWindow(data, range)
    val points = data.getJSONArray("samples")
    require(points.length() <= 420)
    val ordered = sortedMapOf<Instant, T>()
    for (index in 0 until points.length()) {
        val item = points.getJSONObject(index)
        val at = item.timestamp()
        require(at in window.bounds)
        ordered[at] = decode(at, item)
    }
    return window.end to ordered.values.toList()
}
