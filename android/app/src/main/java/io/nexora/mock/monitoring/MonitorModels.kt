package io.nexora.mock.monitoring

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import io.nexora.mock.CpuUiState
import io.nexora.mock.MemoryUiState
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
internal enum class MonitorRange(val label: String, val seconds: Long) {
    Minute("1m", 60), FiveMinutes("5m", 300), FifteenMinutes("15m", 900), Hour("1h", 3600), Day("24h", 86400)
}
private val clockPattern = DateTimeFormatter.ofPattern("HH:mm:ss")
private val stampPattern = DateTimeFormatter.ofPattern("dd MMM · HH:mm:ss z")
// The phone's time zone can change while the process stays alive.
internal val clockLabel: DateTimeFormatter get() = clockPattern.withZone(ZoneId.systemDefault())
internal val stampLabel: DateTimeFormatter get() = stampPattern.withZone(ZoneId.systemDefault())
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

internal data class MonitorHistory(
    val lines: List<TelemetryLine>,
    val unit: String,
    val maximum: Double? = null,
    val window: ClosedRange<Instant>? = null,
)

@Composable
internal fun rememberMonitorHistory(
    state: DemoState, cpu: CpuUiState, memory: MemoryUiState, resource: MonitorResource, range: MonitorRange, nicId: String,
): MonitorHistory {
    val color = MaterialTheme.colorScheme.primary
    val second = MaterialTheme.colorScheme.tertiary
    return when (resource) {
        MonitorResource.Cpu, MonitorResource.Temperature -> remember(cpu.history, cpu.historyEnd, range, resource, color) {
            val usage = resource == MonitorResource.Cpu
            MonitorHistory(listOf(cpu.sensorLine(resource, range, color)), if (usage) "%" else "°C",
                if (usage) 100.0 else null, cpu.window(range))
        }
        MonitorResource.Ram, MonitorResource.Swap ->
            remember(memory.history, memory.historyEnd, memory.capacity(resource), range, resource, color) {
                memory.monitorHistory(resource, range, color)
            }
        MonitorResource.Network -> remember(state.history, range, nicId, color, second) {
            val samples = state.history.window(state.now, range.seconds)
            fun line(name: String, tint: Color, rate: (Rate) -> Long?) = TelemetryLine(name, tint, samples.map {
                TelemetryPoint(it.at, it.network[nicId]?.let(rate)?.div(1024.0))
            })
            MonitorHistory(listOf(line("Download", color) { it.readBytesPerSecond },
                line("Upload", second) { it.writeBytesPerSecond }), "KiB/s")
        }
    }
}
