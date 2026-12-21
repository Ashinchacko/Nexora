package io.nexora.mock

import io.nexora.mock.monitoring.HistoryRequest
import io.nexora.mock.monitoring.HistoryWindow
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import org.json.JSONObject

internal data class MemoryReading(
    val at: Instant,
    val totalBytes: Long?, val usedBytes: Long?, val availableBytes: Long?, val freeBytes: Long?,
    val pageCacheBytes: Long?, val buffersBytes: Long?, val applicationsKernelBytes: Long?,
    val swapTotalBytes: Long?, val swapUsedBytes: Long?, val swapFreeBytes: Long?,
    val usagePercent: Double?,
)

internal data class MemorySample(
    val at: Instant, val usedBytes: Long?, val swapUsedBytes: Long?, val usagePercent: Double? = null,
    val swapUsagePercent: Double? = null, val extrema: MetricExtrema = MetricExtrema(),
    val hasPercentages: Boolean = false,
)

internal data class MemoryUiState(
    val current: MemoryReading? = null,
    val history: List<MemorySample> = emptyList(),
    val historyEnd: Instant? = null,
    val loading: Boolean = true,
    val error: String? = null,
    val historyWindow: HistoryWindow? = null,
    val historyRequest: HistoryRequest? = null,
)

private fun JSONObject.bytes(key: String): Long? {
    if (isNull(key)) return null
    val value = get(key)
    require(value is Int || value is Long)
    return (value as Number).toLong().also { require(it >= 0) }
}

internal fun decodeMemory(data: JSONObject): MemoryReading {
    val swap = data.optJSONObject("swap") ?: JSONObject()
    val total = data.bytes("total_bytes")
    val available = data.bytes("available_bytes")
    val used = data.bytes("used_bytes")
    val swapTotal = swap.bytes("total_bytes")
    val swapFree = swap.bytes("free_bytes")
    val swapUsed = swap.bytes("used_bytes")
    require(total != 0L)
    if (used != null) require(total != null && available != null && used == total - available)
    if (swapUsed != null) require(swapTotal != null && swapFree != null && swapUsed == swapTotal - swapFree)
    val percent = data.measurement("usage_percent")
    if (percent != null) {
        require(total != null && used != null && percent in 0.0..100.0)
        require(kotlin.math.abs(percent - 100.0 * used / total) < 0.001)
    }
    return MemoryReading(
        data.timestamp(), total, used, available, data.bytes("free_bytes"),
        data.bytes("page_cache_bytes"), data.bytes("buffers_bytes"), data.bytes("applications_kernel_bytes"),
        swapTotal, swapUsed, swapFree, percent,
    )
}

internal fun decodeMemoryHistory(data: JSONObject, range: MonitorRange) =
    recordedHistory(data, range) { at, item ->
        fun percent(key: String) = item.measurement(key)?.also { require(it in 0.0..100.0) }
        MemorySample(at, item.bytes("used_bytes"), item.bytes("swap_used_bytes"), percent("usage_percent"),
            percent("swap_usage_percent"), item.extrema(), item.has("usage_percent") || item.has("swap_usage_percent"))
    }
