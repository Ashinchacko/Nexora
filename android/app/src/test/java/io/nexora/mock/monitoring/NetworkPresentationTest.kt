package io.nexora.mock.monitoring

import androidx.compose.ui.graphics.Color
import io.nexora.mock.NetworkNic
import io.nexora.mock.NetworkSample
import io.nexora.mock.NetworkUiState
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.formatNumber
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPresentationTest {
    private val end = Instant.parse("2026-12-19T12:00:00.500Z")
    private val nic = NetworkNic(8, "eth0", "Ethernet", "up", listOf("192.0.2.1/24", "2001:db8::1/64"),
        1000, 0, 1024, 1536.0, 0.0)
    private val state = NetworkUiState(at = end, interfaces = listOf(nic), selected = nic, historyEnd = end, loading = false)

    @Test fun currentRatesUseBinaryUnitsAndDetailsKeepAllAddresses() {
        assertEquals("${formatNumber(1.5)} KiB/s", state.downloadLabel)
        assertEquals("${formatNumber(0.0)} B/s", state.uploadLabel)
        val rows = state.interfaceDetails().toMap()
        assertEquals("Up", rows["Link"])
        assertEquals(nic.addresses.joinToString("\n"), rows["IP address"])
        assertEquals("1000 Mb/s", rows["Link speed"])
        assertEquals(formatBytes(0), rows["Total download"])
        assertEquals(formatBytes(1024), rows["Total upload"])
    }

    @Test fun missingInterfaceNeverUsesAnotherInterfaceOrStaleHistory() {
        val missing = state.copy(selected = null, history = listOf(NetworkSample(end, 1.0, 2.0)))
        assertEquals("Unavailable", missing.downloadLabel)
        assertEquals("Unavailable", missing.uploadLabel)
        assertTrue(missing.interfaceDetails().all { it.second == "Unavailable" })
        assertTrue(missing.monitorHistory(MonitorRange.Minute, Color.White, Color.Gray).lines.all { it.points.isEmpty() })
        assertEquals("Loading…", NetworkUiState().downloadLabel)
    }

    @Test fun disconnectedInterfaceCanReportMissingAndZeroIndependently() {
        val disconnected = state.copy(selected = nic.copy(status = "down", addresses = emptyList(), speedMbps = null,
            download = null, upload = 0.0, sentBytes = null))
        val rows = disconnected.interfaceDetails().toMap()
        assertEquals("Down", rows["Link"])
        assertEquals("Unavailable", rows["IP address"])
        assertEquals("Unavailable", rows["Link speed"])
        assertEquals("Unavailable", rows["Total upload"])
        assertEquals("Unavailable", disconnected.downloadLabel)
        assertEquals(state.uploadLabel, disconnected.uploadLabel)
    }

    @Test fun bothDirectionsShareOneAxisAndKeepIndependentGaps() {
        val input = state.copy(history = listOf(
            NetworkSample(end.minusSeconds(61), 2147483648.0, null),
            NetworkSample(end.minusSeconds(60), 524288.0, 0.0),
            NetworkSample(end.minusSeconds(3), null, 1048576.0),
            NetworkSample(end, 0.0, null),
        ))
        val chart = input.monitorHistory(MonitorRange.Minute, Color.White, Color.Gray)
        assertEquals("MiB/s", chart.unit)
        assertEquals(end.minusSeconds(60)..end, chart.window)
        assertEquals(listOf("Download", "Upload"), chart.lines.map { it.name })
        assertEquals(listOf(Color.White, Color.Gray), chart.lines.map { it.color })
        val (down, up) = chart.lines
        assertEquals(listOf(0.5, null, 0.0), down.points.map { it.value })
        assertEquals(listOf(0.0, 1.0, null), up.points.map { it.value })
        assertEquals(down.points.map { it.at }, up.points.map { it.at })
    }
}
