package io.nexora.mock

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

internal data class CpuSample(val at: Instant, val usagePercent: Double?, val temperatureC: Double? = null)

internal data class CpuUiState(
    val current: CpuReading? = null,
    val history: List<CpuSample> = emptyList(),
    val historyEnd: Instant? = null,
    val loading: Boolean = true,
    val error: String? = null,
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
    recordedHistory(data, range) { at, item -> CpuSample(at, item.usage(), item.temperature()) }

internal fun <T> recordedHistory(
    data: JSONObject, range: MonitorRange, decode: (Instant, JSONObject) -> T,
): Pair<Instant, List<T>> {
    val end = data.timestamp()
    val points = data.getJSONArray("samples")
    val start = end.minusSeconds(range.seconds)
    var previous: Instant? = null
    return end to List(points.length()) { index ->
        val item = points.getJSONObject(index)
        val at = item.timestamp()
        require(at in start..end && (previous == null || at > previous))
        previous = at
        decode(at, item)
    }
}
