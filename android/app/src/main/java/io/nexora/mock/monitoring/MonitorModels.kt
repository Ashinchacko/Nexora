package io.nexora.mock.monitoring

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import io.nexora.mock.CpuUiState
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

internal enum class MonitorResource(val title: String, val unit: String) {
    Cpu("CPU", "%"), Ram("RAM", "GiB"), Network("Network", "KiB/s"), Swap("Swap", "GiB"), Temperature("Temperature", "°C")
}
internal enum class MonitorRange(val label: String, val seconds: Long) {
    Minute("1m", 60), FiveMinutes("5m", 300), FifteenMinutes("15m", 900), Hour("1h", 3600), Day("24h", 86400)
}
internal val clockLabel: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC)
internal val stampLabel: DateTimeFormatter = DateTimeFormatter.ofPattern("dd MMM · HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC)
internal fun percent(value: Double?) = value?.let { "${formatNumber(it)}%" } ?: "Unavailable"
internal fun temperature(value: Double?) = value?.let { "${formatNumber(it)} °C" } ?: "Unavailable"
internal fun rate(value: Long?) = value?.let { "${formatBytes(it)}/s" } ?: "Unavailable"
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
    fun mhz(value: Double?) = value?.let { "${formatNumber(it)} MHz" } ?: missingLabel
    return listOf(
        "Model" to (current?.model ?: missingLabel),
        "Topology" to topology(),
        "Inventory clock" to mhz(current?.inventoryMhz),
        "Current frequency" to mhz(current?.frequencyMhz),
        "Load average (1 / 5 / 15 min)" to (current?.loadAverage?.joinToString(" / ", postfix = " tasks") {
            "%.2f".format(java.util.Locale.ROOT, it)
        } ?: missingLabel),
    )
}

internal fun CpuUiState.window(range: MonitorRange): ClosedRange<Instant>? =
    historyEnd?.let { it.minusSeconds(range.seconds)..it }

internal fun CpuUiState.sensorLine(resource: MonitorResource, range: MonitorRange, color: Color): TelemetryLine {
    require(resource.usesCpu)
    val usage = resource == MonitorResource.Cpu
    val window = window(range)
    val points = history.mapNotNull { sample ->
        if (window == null || sample.at !in window) null
        else TelemetryPoint(sample.at, if (usage) sample.usagePercent else sample.temperatureC)
    }
    return TelemetryLine(if (usage) "Utilization" else "CPU package", color, points)
}

@Composable
internal fun rememberTelemetryLines(
    state: DemoState, cpu: CpuUiState, resource: MonitorResource, range: MonitorRange, nicId: String,
): List<TelemetryLine> {
    val color = MaterialTheme.colorScheme.primary
    val second = MaterialTheme.colorScheme.tertiary
    if (resource.usesCpu) return remember(cpu.history, cpu.historyEnd, range, resource, color) {
        listOf(cpu.sensorLine(resource, range, color))
    }
    return remember(state.history, range, resource, nicId, color, second) {
        previewLines(state.history.window(state.now, range.seconds), resource, nicId, color, second)
    }
}

private fun previewLines(samples: List<MetricSample>, resource: MonitorResource, nicId: String, color: Color, second: Color): List<TelemetryLine> {
    fun line(name: String, tint: Color, value: (MetricSample) -> Double?) = TelemetryLine(name, tint, samples.map { TelemetryPoint(it.at, value(it)) })
    return when (resource) {
        MonitorResource.Cpu, MonitorResource.Temperature -> error("CPU sensors require server readings")
        MonitorResource.Ram -> listOf(line("Used RAM", color) { it.memoryUsedBytes?.div(GIB.toDouble()) })
        MonitorResource.Swap -> listOf(line("Used swap", color) { it.swapUsedBytes?.div(GIB.toDouble()) })
        MonitorResource.Network -> listOf(line("Download", color) { it.network[nicId]?.readBytesPerSecond?.div(1024.0) }, line("Upload", second) { it.network[nicId]?.writeBytesPerSecond?.div(1024.0) })
    }
}
