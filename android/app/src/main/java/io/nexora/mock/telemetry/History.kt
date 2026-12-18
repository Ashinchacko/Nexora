package io.nexora.mock.telemetry

import java.net.URLEncoder
import java.time.Instant
import java.util.UUID
import org.json.JSONObject

internal enum class Series(val wire: String, val unit: String, val scope: String? = null) {
    CPU("cpu.utilization_percent", "percent"),
    MEMORY("memory.used_bytes", "bytes"),
    SWAP("swap.used_bytes", "bytes"),
    CORE("cpu.core_utilization_percent", "percent", "core"),
    TEMPERATURE("temperature.celsius", "celsius", "sensor"),
    RX("network.rx_bytes_per_second", "bytes_per_second", "interface"),
    TX("network.tx_bytes_per_second", "bytes_per_second", "interface"),
    STORAGE("storage.used_bytes", "bytes", "filesystem"),
    READ("disk_io.read_bytes_per_second", "bytes_per_second", "device"),
    WRITE("disk_io.write_bytes_per_second", "bytes_per_second", "device")
}

internal class HistoryQuery(
    val from: Instant,
    val to: Instant,
    val stepSeconds: Int,
    series: List<Series>,
    val resourceId: String? = null
) {
    val series = series.toList()
    val buckets: Int

    init {
        require(stepSeconds in setOf(5, 15, 60, 300))
        require(from < to && to.epochSecond - from.epochSecond <= 86400)
        require(listOf(from, to).all { it.nano == 0 && it.epochSecond % stepSeconds == 0L })
        require(series.size in 1..4 && series.distinct().size == series.size)
        val scope = series.first().scope
        require(series.all { it.scope == scope })
        require(if (scope == null) resourceId == null else !resourceId.isNullOrBlank())
        buckets = ((to.epochSecond - from.epochSecond) / stepSeconds).toInt()
        require(buckets * series.size <= 1000)
    }

    fun path(serverTime: Instant): String {
        require(to <= serverTime) // Aligned end excludes the open bucket.
        val names = series.joinToString(",") { it.wire }
        val resource = resourceId?.let {
            "&resource_id=" + URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }.orEmpty()
        return "/api/v1/metrics/history?from=$from&to=$to&step_seconds=$stepSeconds&series=$names$resource"
    }
}

internal data class Bucket(
    val start: Instant, val sampleCount: Int, val min: Double?, val max: Double?,
    val mean: Double?, val reason: String?
)

internal data class History(
    val serverId: UUID, val bootId: String, val servedAt: Instant,
    val query: HistoryQuery, val series: Map<Series, List<Bucket>>
)

private fun JSONObject.textOrNull(key: String): String? {
    val value = get(key)
    if (value === JSONObject.NULL) return null
    require(value is String)
    return value
}

private fun JSONObject.utcTime(key: String): Instant {
    val text = requireNotNull(textOrNull(key))
    require(text.endsWith("Z"))
    return Instant.parse(text)
}

private fun JSONObject.stat(key: String): Double? {
    val value = get(key)
    if (value === JSONObject.NULL) return null
    require(value is Number)
    return value.toDouble().also { require(it.isFinite()) }
}

private fun JSONObject.bucket(expected: Instant, metric: Series): Bucket {
    require(utcTime("bucket_start") == expected)
    val count = get("sample_count")
    require(count is Int && count >= 0)
    val min = stat("min")
    val max = stat("max")
    val mean = stat("mean")
    val reason = textOrNull("reason")
    if (count == 0) {
        require(min == null && max == null && mean == null)
        require(reason == "no_observation" || reason == "not_retained")
    } else {
        require(reason == null && min != null && max != null && mean != null)
        require(min <= mean && mean <= max)
        require(metric.unit == "celsius" || min >= 0)
        require(metric.unit != "percent" || max <= 100)
    }
    return Bucket(expected, count, min, max, mean, reason)
}

internal fun parseHistory(raw: String, query: HistoryQuery): History = try {
    val root = JSONObject(raw)
    val id = requireNotNull(root.textOrNull("server_id"))
    val server = UUID.fromString(id)
    require(server.toString().equals(id, ignoreCase = true))
    val boot = requireNotNull(root.textOrNull("boot_id")).also { require(it.isNotBlank()) }
    val served = root.utcTime("served_at")
    require(root.utcTime("from") == query.from && root.utcTime("to") == query.to)
    require(query.to <= served && root.get("step_seconds") == query.stepSeconds)
    val rows = root.getJSONArray("series")
    require(rows.length() == query.series.size)
    val result = mutableMapOf<Series, List<Bucket>>()
    repeat(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        val name = row.textOrNull("name")
        val metric = requireNotNull(query.series.find { it.wire == name })
        require(metric !in result && row.textOrNull("unit") == metric.unit)
        require(row.textOrNull("resource_id") == query.resourceId)
        val points = row.getJSONArray("points")
        require(points.length() == query.buckets)
        result[metric] = List(query.buckets) { i ->
            val expected = query.from.plusSeconds(i.toLong() * query.stepSeconds)
            points.getJSONObject(i).bucket(expected, metric)
        }
    }
    History(server, boot, served, query, result)
} catch (_: org.json.JSONException) {
    throw IllegalArgumentException("Invalid history response")
} catch (_: java.time.DateTimeException) {
    throw IllegalArgumentException("Invalid history timestamp")
}
