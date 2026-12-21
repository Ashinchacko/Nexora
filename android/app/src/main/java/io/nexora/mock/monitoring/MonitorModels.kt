package io.nexora.mock.monitoring

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import io.nexora.mock.CpuUiState
import io.nexora.mock.MemoryUiState
import io.nexora.mock.NetworkUiState
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

internal enum class MonitorResource(val title: String) {
    Cpu("CPU"), Ram("RAM"), Network("Network"), Swap("Swap"), Temperature("Temperature")
}
internal enum class MonitorRange(val label: String, val seconds: Long, val intervalMs: Long) {
    Minute("1m", 60, 1_000), FiveMinutes("5m", 300, 2_000), FifteenMinutes("15m", 900, 5_000),
    Hour("1h", 3600, 15_000), Day("24h", 86400, 300_000),
}

internal data class HistoryRequest(val range: MonitorRange, val end: Instant? = null) {
    val start get() = end?.minusSeconds(range.seconds)
}

internal data class HistoryWindow(
    val start: Instant, val end: Instant, val earliest: Instant?, val intervalMs: Long,
) {
    val bounds get() = start..end
}

internal fun historyLabel(at: Instant, range: MonitorRange, zone: ZoneId = ZoneId.systemDefault()): String {
    val pattern = when (range) {
        MonitorRange.Minute -> "HH:mm:ss"
        MonitorRange.Day -> "dd MMM, HH:mm"
        else -> "HH:mm"
    }
    return DateTimeFormatter.ofPattern(pattern).withZone(zone).format(at)
}

internal fun historyPageEnd(anchor: Instant?, pagesBack: Int, range: MonitorRange): Instant? =
    anchor?.takeIf { pagesBack > 0 }?.minusSeconds(pagesBack * range.seconds)

internal data class StorageHistoryControls(val paging: HistoryPaging, val onRange: (MonitorRange) -> Unit)

internal val LocalStorageHistoryControls = compositionLocalOf<StorageHistoryControls?> { null }

internal data class HistoryPaging(
    val request: HistoryRequest,
    val previous: (HistoryWindow) -> Unit,
    val next: () -> Unit,
)

@Composable
internal fun rememberHistoryPaging(range: MonitorRange, vararg keys: Any?): HistoryPaging {
    var anchor by rememberSaveable(range, *keys) { mutableStateOf<Long?>(null) }
    var pagesBack by rememberSaveable(range, *keys) { mutableIntStateOf(0) }
    val end = historyPageEnd(anchor?.let(Instant::ofEpochMilli), pagesBack, range)
    return HistoryPaging(HistoryRequest(range, end), previous = { window ->
        if (canPageBack(window)) {
            if (pagesBack == 0) anchor = window.end.toEpochMilli()
            pagesBack++
        }
    }, next = {
        if (pagesBack > 0) pagesBack--
    })
}

internal fun canPageBack(window: HistoryWindow?): Boolean =
    window?.earliest?.let { it < window.start } == true

internal fun historyNotice(history: MonitorHistory, range: MonitorRange): String? {
    val window = history.metadata ?: return null
    val values = history.lines.flatMap { line -> line.points.filter { it.value != null } }.groupBy { it.at }.toSortedMap()
    if (values.isEmpty()) return "No recorded history"
    val maxGap = history.maximumGapMs ?: window.intervalMs * 2
    val counts = values.values.map { sameTime -> sameTime.maxOf { it.sampleCount ?: 0L } }
    val counted = counts.any { it > 0 }
    val coveredMs = if (counted) {
        counts.sum().coerceAtMost(range.seconds) * 1_000
    } else {
        val measuredInterval = minOf(window.intervalMs, 3_000L)
        measuredInterval + values.entries.zipWithNext().sumOf { (first, second) ->
            val gap = second.key.toEpochMilli() - first.key.toEpochMilli()
            if (gap <= maxGap && second.value.any { !it.gapBefore }) gap else measuredInterval
        }
    }
    val seconds = range.seconds
    val tolerance = if (counted) minOf(maxGap, 8_000) else maxGap
    if (coveredMs >= seconds * 1_000 - tolerance) return null
    val available = if (coveredMs < 60_000) "${(coveredMs / 1_000).coerceAtLeast(1)}s" else "${coveredMs / 60_000} min"
    val total = if (range == MonitorRange.Day) range.label else if (range == MonitorRange.Minute) "60s" else "${seconds / 60} min"
    val amount = if (available.endsWith(" min") && total.endsWith(" min")) available.removeSuffix(" min") else available
    return "Collecting history · $amount of $total available"
}
private val clockPattern = DateTimeFormatter.ofPattern("HH:mm:ss")
private val stampPattern = DateTimeFormatter.ofPattern("dd MMM · HH:mm:ss z")
// The phone's time zone can change while the process stays alive.
internal val clockLabel: DateTimeFormatter get() = clockPattern.withZone(ZoneId.systemDefault())
internal val stampLabel: DateTimeFormatter get() = stampPattern.withZone(ZoneId.systemDefault())
internal fun percent(value: Double?) = value?.let { "${formatNumber(it)}%" } ?: "Unavailable"
internal fun temperature(value: Double?) = value?.let { "${formatNumber(it)} °C" } ?: "Unavailable"
internal fun percentOf(value: Long?, total: Long) = value?.takeIf { total > 0 }?.let { it * 100.0 / total }
internal fun List<MetricSample>.window(end: Instant, seconds: Long): List<MetricSample> {
    val start = end.minusSeconds(seconds)
    val found = binarySearchBy(start) { it.at }
    val from = if (found >= 0) found else -found - 1
    return subList(from, size)
}
internal fun niceCeiling(value: Double): Double {
    if (value <= 0) return 1.0
    val step = 10.0.pow(floor(log10(value))) / 2
    return ceil(value / step) * step
}
// Presentation threshold only. This does not trigger host alarms.
internal fun isCriticalTemperature(value: Double?): Boolean = value != null && value >= 95.0

@Composable
internal fun goodColor(): Color = MaterialTheme.colorScheme.onSurface

internal val MonitorResource.usesCpu: Boolean
    get() = this == MonitorResource.Cpu || this == MonitorResource.Temperature

internal val MonitorResource.usesMemory: Boolean
    get() = this == MonitorResource.Ram || this == MonitorResource.Swap

internal val CpuUiState.missingLabel: String
    get() = if (loading && current == null) "Loading…" else "Unavailable"

internal fun CpuUiState.topology(compact: Boolean = false): String {
    val parts = listOfNotNull(
        current?.cores?.let { if (compact) "${it}C" else "$it cores" },
        current?.threads?.let { if (compact) "${it}T" else "$it threads" },
    )
    return parts.joinToString(" / ").ifEmpty { missingLabel }
}

internal fun CpuUiState.processorDetails(): List<Pair<String, String>> {
    val processor = current ?: return emptyList()
    return buildList {
        processor.model?.let { add("Model" to it) }
        if (processor.cores != null || processor.threads != null) add("Topology" to topology())
        processor.frequencyMhz?.let { add("Current frequency" to "${formatNumber(it)} MHz") }
    }
}

internal fun CpuUiState.temperatureLabel(): String = when (current?.temperatureSource) {
    "core" -> "CPU core temperature"
    "thermal_zone" -> "CPU temperature"
    else -> "CPU package temperature"
}

internal fun CpuUiState.window(range: MonitorRange): ClosedRange<Instant>? =
    historyWindow?.bounds ?: historyEnd?.let { it.minusSeconds(range.seconds)..it }

internal fun CpuUiState.sensorLine(resource: MonitorResource, range: MonitorRange, color: Color): TelemetryLine {
    require(resource.usesCpu)
    val usage = resource == MonitorResource.Cpu
    val window = window(range)
    val points = history.mapNotNull { sample ->
        if (window == null || sample.at !in window) null
        else sample.extrema.point(sample.at, if (usage) sample.usagePercent else sample.temperatureC, if (usage) 0 else 1)
    }
    return TelemetryLine(if (usage) "Utilization" else "CPU temperature", color, points)
}

internal data class MonitorHistory(
    val lines: List<TelemetryLine>,
    val unit: String,
    val maximum: Double? = null,
    val window: ClosedRange<Instant>? = null,
    val metadata: HistoryWindow? = null,
    val maximumGapMs: Long? = metadata?.let { it.intervalMs * 2 },
)

internal fun MonitorHistory.bounds(): Pair<Double, Double> {
    maximum?.let { return 0.0 to it }
    val peak = lines.maxOfOrNull { line -> line.points.maxOfOrNull { it.maximum ?: it.value ?: 0.0 } ?: 0.0 } ?: 0.0
    if (unit != "°C") return 0.0 to niceCeiling(peak)
    val low = lines.minOfOrNull { line -> line.points.mapNotNull { it.minimum ?: it.value }.minOrNull() ?: 0.0 } ?: 0.0
    return (floor(low / 5.0) * 5.0 - 5.0) to (ceil(peak / 5.0) * 5.0 + 5.0)
}

@Composable
internal fun rememberMonitorHistory(
    cpu: CpuUiState, memory: MemoryUiState, network: NetworkUiState, resource: MonitorResource, range: MonitorRange,
    request: HistoryRequest = HistoryRequest(range),
): MonitorHistory {
    val color = MaterialTheme.colorScheme.primary
    val second = MaterialTheme.colorScheme.tertiary
    val recorded = when {
        resource.usesCpu -> cpu.historyRequest
        resource.usesMemory -> memory.historyRequest
        else -> network.historyRequest
    }
    val history = when (resource) {
        MonitorResource.Cpu, MonitorResource.Temperature -> remember(cpu.history, cpu.historyEnd, cpu.historyWindow, range, resource, color) {
            val usage = resource == MonitorResource.Cpu
            MonitorHistory(listOf(cpu.sensorLine(resource, range, color)), if (usage) "%" else "°C",
                if (usage) 100.0 else null, cpu.window(range), cpu.historyWindow,
                maximumGapMs = cpu.historyWindow?.let { if (usage) it.intervalMs * 2 else maxOf(30_000, it.intervalMs * 2) })
        }
        MonitorResource.Ram, MonitorResource.Swap ->
            remember(memory.history, memory.historyEnd, memory.historyWindow, memory.capacity(resource), range, resource, color) {
                memory.monitorHistory(resource, range, color)
            }
        MonitorResource.Network -> remember(network.history, network.historyEnd, network.historyWindow, network.selectionKey, range, color, second) {
            network.monitorHistory(range, color, second)
        }
    }
    return if (recorded == null || recorded == request) history
    else history.copy(lines = history.lines.map { it.copy(points = emptyList()) }, window = null, metadata = null)
}
