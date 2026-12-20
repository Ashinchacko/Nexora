package io.nexora.mock.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.*
import io.nexora.mock.R
import io.nexora.mock.design.*
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import io.nexora.mock.monitoring.*

@Composable internal fun SettingsScreen(profile: ServerProfile, appearance: Appearance, onTheme: (Appearance) -> Unit,
                                    onOpen: (String) -> Unit, onPower: () -> Unit, modifier: Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingRow("Account & server connection", profile.name, { SettingIcon(DashGlyph.Account) }) { onOpen("Account") }
        SettingRow("Notifications", "Choose which server alerts Nexora can send", {
            Icon(painterResource(R.drawable.ic_notification_bell), null, Modifier.size(22.dp))
        }) { onOpen("Notification Settings") }
        ShadedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SettingBadge { Icon(painterResource(R.drawable.ic_settings_appearance), null, Modifier.size(22.dp)) }
                    Text("Appearance", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                NexoraSegments(Appearance.entries.map { it.label }, appearance.ordinal, { onTheme(Appearance.entries[it]) })
                MotionHapticsSetting()
            }
        }
        SectionTitle("Host tools")
        SettingRow("Backup", "Btrfs system restore points", { SettingIcon(DashGlyph.Storage) }) { onOpen("Backup") }
        SettingRow("Updates", "Package and security notices", { SettingIcon(DashGlyph.Shield) }) { onOpen("Updates") }
        SettingRow("Power", "Reboot, shut down or wake the simulated host", { SettingIcon(DashGlyph.Power) }, onPower)
        SectionTitle("Reference")
        SettingRow("Bundled snapshot", "Inspect the original fixed-time fixture", { SettingIcon(DashGlyph.Logs) }) { onOpen("Reference snapshot") }
    }
}
@Composable private fun SettingRow(title: String, detail: String, icon: @Composable () -> Unit, onClick: () -> Unit) {
    ShadedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SettingBadge(icon)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                MetricLabel(detail)
            }
            DashIcon(DashGlyph.Arrow, MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(16.dp))
        }
    }
}

@Composable private fun SettingBadge(icon: @Composable () -> Unit) {
    Box(Modifier.size(38.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true), contentAlignment = Alignment.Center) { icon() }
}

@Composable private fun SettingIcon(glyph: DashGlyph) {
    DashIcon(glyph, MaterialTheme.colorScheme.onSurface, Modifier.size(22.dp))
}

@Composable internal fun ReferenceSnapshotScreen(result: SnapshotState, reload: () -> Unit, modifier: Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MotionDestination(result::class) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (result) {
                    SnapshotState.Loading -> { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Reading bundled sample…") }
                    SnapshotState.Unavailable -> Text("Bundled sample unavailable. Your profile and simulation are unchanged.")
                    is SnapshotState.Ready -> {
                        val s = result.snapshot
                        InfoList("Fixed reference", listOf("Host" to s.hostName, "Collected" to stampLabel.format(s.collectedAt),
                            "Freshness at demo reference time" to if (DemoFreshness.isStale(s.collectedAt)) "Stale" else "Fresh",
                            "Missing readings" to s.missingCount.toString(), "CPU" to percent(s.cpuUsagePercent), "Memory used" to formatBytes(s.memoryUsedBytes),
                            "Services" to s.services.size.toString(), "Mounts" to s.filesystems.size.toString()))
                        MetricLabel("Reload reads the same bundled fixture, not the running simulation.")
                    }
                }
            }
        }
        MotionOutlinedButton(enabled = result != SnapshotState.Loading, onClick = reload) { Text(if (result == SnapshotState.Unavailable) "Retry sample" else "Reload fixture") }
    }
}
