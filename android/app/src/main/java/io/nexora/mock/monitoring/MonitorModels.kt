package io.nexora.mock.monitoring

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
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
// Presentation threshold for the simulated CPU package reading, not a host alarm.
internal fun isCriticalTemperature(value: Double?): Boolean = value != null && value >= 95.0

@Composable
internal fun goodColor(): Color = MaterialTheme.colorScheme.onSurface

internal fun telemetryLines(samples: List<MetricSample>, resource: MonitorResource, nicId: String, color: Color, second: Color): List<TelemetryLine> {
    fun line(name: String, tint: Color, value: (MetricSample) -> Double?) = TelemetryLine(name, tint, samples.map { TelemetryPoint(it.at, value(it)) })
    return when (resource) {
        MonitorResource.Cpu -> listOf(line("Utilization", color) { it.cpuPercent })
        MonitorResource.Ram -> listOf(line("Used RAM", color) { it.memoryUsedBytes?.div(GIB.toDouble()) })
        MonitorResource.Swap -> listOf(line("Used swap", color) { it.swapUsedBytes?.div(GIB.toDouble()) })
        MonitorResource.Temperature -> listOf(line("CPU package", color) { it.temperatureC })
        MonitorResource.Network -> listOf(line("Download", color) { it.network[nicId]?.readBytesPerSecond?.div(1024.0) }, line("Upload", second) { it.network[nicId]?.writeBytesPerSecond?.div(1024.0) })
    }
}
