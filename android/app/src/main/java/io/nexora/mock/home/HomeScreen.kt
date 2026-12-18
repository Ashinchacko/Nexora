package io.nexora.mock.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.nexora.mock.*
import io.nexora.mock.R
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.*
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@Composable
internal fun HomeScreen(snapshot: Snapshot, name: String, onServices: () -> Unit, onStorage: () -> Unit, modifier: Modifier) {
    BoxWithConstraints(modifier) {
        val pair = maxWidth >= 380.dp && LocalDensity.current.fontScale <= 1.2f
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(name, style = MaterialTheme.typography.headlineSmall)
            MetricLabel("${snapshot.hostName} · Bundled sample, not live")
            MetricLabel("Collected ${DateTimeFormatter.ofPattern("dd MMM uuuu · HH:mm 'UTC'").withZone(ZoneOffset.UTC).format(snapshot.collectedAt)}")
            if (DemoFreshness.isStale(snapshot.collectedAt) || snapshot.missingCount > 0) {
                SummaryRow(R.drawable.ic_attention, "Snapshot quality", listOfNotNull(
                    if (DemoFreshness.isStale(snapshot.collectedAt)) "Stale: ${DemoFreshness.age(snapshot.collectedAt).toMinutes()} min at fixed demo reference time" else null,
                    if (snapshot.missingCount > 0) "Partial: ${snapshot.missingCount} readings unavailable" else null
                ).joinToString(" · "), attention = true)
            }
            SectionTitle("Resources")
            if (pair) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CpuCard(snapshot.cpuUsagePercent, Modifier.weight(1f)); MemoryCard(snapshot, Modifier.weight(1f))
            } else {
                CpuCard(snapshot.cpuUsagePercent, Modifier.fillMaxWidth()); MemoryCard(snapshot, Modifier.fillMaxWidth())
            }
            SectionTitle("Attention & inspection")
            val failed = snapshot.services.count { it.status == "Failed" }
            SummaryRow(R.drawable.ic_services, "Services", if (snapshot.services.isEmpty()) "Unavailable" else
                "${snapshot.services.count { it.status == "Running" }} running · $failed failed · ${snapshot.services.count { it.status == "Stopped" }} stopped",
                attention = failed > 0, critical = failed > 0)
            MotionOutlinedButton(onClick = onServices, modifier = Modifier.fillMaxWidth()) { Text("Inspect failed services ($failed)") }
            SummaryRow(R.drawable.ic_storage, "Mounted filesystems", "${snapshot.filesystems.size} mounts · ${snapshot.filesystems.count { it.availableBytes == null }} free-space readings unavailable")
            MotionOutlinedButton(onClick = onStorage, modifier = Modifier.fillMaxWidth()) { Text("Inspect mount capacities") }
            SummaryRow(R.drawable.ic_attention, "Updates · demo notice", "${snapshot.updates.available ?: "Unavailable"} available · ${snapshot.updates.security ?: "Unavailable"} security. Update actions are not supported in this offline demo.", attention = (snapshot.updates.security ?: 0) > 0)
        }
    }
}
