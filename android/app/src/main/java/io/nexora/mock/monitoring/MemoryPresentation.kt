package io.nexora.mock.monitoring

import androidx.compose.ui.graphics.Color
import io.nexora.mock.MemoryUiState
import io.nexora.mock.design.TelemetryLine
import io.nexora.mock.design.TelemetryPoint
import io.nexora.mock.design.formatBytes

internal val MemoryUiState.missingLabel: String
    get() = if (loading && current == null) "Loading…" else "Unavailable"

internal fun MemoryUiState.byteLabel(value: Long?): String =
    value?.let(::formatBytes) ?: missingLabel

internal fun MemoryUiState.capacity(resource: MonitorResource): Long? =
    if (resource == MonitorResource.Ram) current?.totalBytes else current?.swapTotalBytes

internal fun MemoryUiState.usageLabel(resource: MonitorResource): String {
    val reading = current ?: return missingLabel
    if (resource == MonitorResource.Ram) return percent(reading.usagePercent)
    val total = reading.swapTotalBytes ?: return missingLabel
    val used = reading.swapUsedBytes ?: return missingLabel
    return percent(if (total == 0L && used == 0L) 0.0 else percentOf(used, total))
}

internal fun MemoryUiState.breakdown() = listOf(
    "Installed" to byteLabel(current?.totalBytes),
    "Applications / kernel" to byteLabel(current?.applicationsKernelBytes),
    "Free" to byteLabel(current?.freeBytes),
    "Page cache" to byteLabel(current?.pageCacheBytes),
    "Buffers" to byteLabel(current?.buffersBytes),
    "Swap used" to byteLabel(current?.swapUsedBytes),
    "Swap capacity" to byteLabel(current?.swapTotalBytes),
)

internal fun MemoryUiState.swapAllocation() = listOf(
    "Used" to byteLabel(current?.swapUsedBytes),
    "Remaining" to byteLabel(current?.swapFreeBytes),
    "Utilization" to usageLabel(MonitorResource.Swap),
)

internal fun MemoryUiState.monitorHistory(resource: MonitorResource, range: MonitorRange, color: Color): MonitorHistory {
    require(resource.usesMemory)
    val ram = resource == MonitorResource.Ram
    val window = historyEnd?.let { it.minusSeconds(range.seconds)..it }
    val samples = history.filter { window != null && it.at in window }
    val capacity = capacity(resource)
    // A capacity change must not clip an older, larger observation.
    val peak = samples.maxOfOrNull { (if (ram) it.usedBytes else it.swapUsedBytes) ?: 0L } ?: 0L
    val upper = maxOf(capacity ?: 0L, peak)
    val (unit, divisor) = when {
        upper >= (1L shl 40) -> "TiB" to (1L shl 40)
        upper >= (1L shl 30) -> "GiB" to (1L shl 30)
        else -> "MiB" to (1L shl 20)
    }
    val points = samples.map {
        val bytes = if (ram) it.usedBytes else it.swapUsedBytes
        TelemetryPoint(it.at, bytes?.div(divisor.toDouble()))
    }
    val line = TelemetryLine(if (ram) "Used RAM" else "Used swap", color, points)
    return MonitorHistory(listOf(line), unit, upper / divisor.toDouble(), window)
}
