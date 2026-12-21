package io.nexora.mock.monitoring

import androidx.compose.ui.graphics.Color
import io.nexora.mock.NetworkSample
import io.nexora.mock.NetworkUiState
import io.nexora.mock.design.TelemetryLine
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.formatNumber

internal val NetworkUiState.selectionKey get() = selected?.let { it.index to it.name }
internal val NetworkUiState.missingLabel: String
    get() = if (loading && selected == null) "Loading…" else "Unavailable"

internal enum class RateUnit(val label: String, val divisor: Double) {
    Bytes("B/s", 1.0), KiB("KiB/s", 1024.0), MiB("MiB/s", 1048576.0), GiB("GiB/s", 1073741824.0)
}

internal fun rateUnit(bytesPerSecond: Double) =
    RateUnit.entries.lastOrNull { it.divisor <= bytesPerSecond } ?: RateUnit.Bytes

internal fun formatRate(value: Double, unit: String): String {
    val amount = if (value > 0 && value < 0.1) "<${formatNumber(0.1)}" else formatNumber(value)
    return "$amount $unit"
}

private fun NetworkUiState.rate(bytesPerSecond: Double?): String {
    if (bytesPerSecond == null) return missingLabel
    val unit = rateUnit(bytesPerSecond)
    return formatRate(bytesPerSecond / unit.divisor, unit.label)
}

internal val NetworkUiState.downloadLabel get() = rate(selected?.download)
internal val NetworkUiState.uploadLabel get() = rate(selected?.upload)

internal fun NetworkUiState.interfaceDetails(): List<Pair<String, String>> {
    val nic = selected
    return listOf(
        "Link" to (nic?.status?.replaceFirstChar { it.uppercase() } ?: missingLabel),
        "Interface" to (nic?.name ?: missingLabel),
        "Type" to (nic?.kind ?: missingLabel),
        "IP address" to (nic?.addresses?.joinToString("\n")?.ifBlank { missingLabel } ?: missingLabel),
        "Link speed" to (nic?.speedMbps?.takeIf { it > 0 }?.let { "$it Mb/s" } ?: missingLabel),
        "Total download" to (nic?.receivedBytes?.let(::formatBytes) ?: missingLabel),
        "Total upload" to (nic?.sentBytes?.let(::formatBytes) ?: missingLabel),
    )
}

internal fun NetworkUiState.monitorHistory(range: MonitorRange, downloadColor: Color, uploadColor: Color): MonitorHistory {
    val window = historyWindow?.bounds ?: historyEnd?.let { it.minusSeconds(range.seconds)..it }
    val samples = if (selected == null || window == null) emptyList() else history.filter { it.at in window }
    // Both directions share an axis, timestamp list and unit. Missing rates break only their own path.
    val peak = samples.maxOfOrNull { sample ->
        maxOf(sample.download ?: 0.0, sample.upload ?: 0.0, sample.extrema.maximums.filterNotNull().maxOrNull() ?: 0.0)
    } ?: 0.0
    val unit = rateUnit(peak)
    fun line(name: String, color: Color, lane: Int, rate: (NetworkSample) -> Double?) = TelemetryLine(name, color,
        samples.map { it.extrema.point(it.at, rate(it), lane, unit.divisor) })
    return MonitorHistory(listOf(
        line("Download", downloadColor, 0) { it.download },
        line("Upload", uploadColor, 1) { it.upload },
    ), unit.label, window = window, metadata = historyWindow)
}
