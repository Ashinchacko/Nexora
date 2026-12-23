package io.nexora.mock.driveprotection

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.*
import kotlinx.coroutines.delay

private data class Review(val action: ProtectionAction, val incident: ProtectionIncident? = null)

@Composable
internal fun ProtectionScreen(
    report: ProtectionReport?, issue: String?, busy: Boolean, canAuthorize: Boolean,
    selectedId: String?, refresh: () -> Unit, control: (ProtectionAction, String?) -> Unit,
    modifier: Modifier = Modifier, demo: Boolean = false, refreshing: Boolean = false,
) {
    var review by remember { mutableStateOf<Review?>(null) }
    var expanded by rememberSaveable(selectedId) { mutableStateOf<String?>(selectedId) }
    val observedAt = report?.observedAt ?: 0L
    val receivedAt = remember(observedAt) { SystemClock.elapsedRealtime() }
    var now by remember(observedAt) { mutableLongStateOf(observedAt) }
    val active = report?.incidents.orEmpty()
    val pending = active.any { it.active && !it.acknowledged && it.shutdownAt != null }
    LaunchedEffect(pending, observedAt) {
        while (pending) {
            now = observedAt + (SystemClock.elapsedRealtime() - receivedAt) / 1000
            delay(1000)
        }
    }
    NexoraRefreshBox(refreshing, refresh, modifier.fillMaxSize(), enabled = !busy && !demo) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ShadedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (demo) MetricLabel("Preview data")
                        if (report == null) {
                            Text(issue ?: "Loading Drive Protection…")
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text("Automatic protective shutdown", style = MaterialTheme.typography.titleSmall)
                                    MetricLabel("Countdown of ${report.countdownSeconds / 60} minutes")
                                }
                                Switch(report.enabled, onCheckedChange = {
                                    review = Review(if (it) ProtectionAction.Enable else ProtectionAction.Disable)
                                }, enabled = canAuthorize && !busy)
                            }
                            MetricLabel(if (issue == null) "Independent monitoring active" else "Showing last known status")
                            if (!canAuthorize && !demo) MetricLabel("Set up pinned SSH to change protection settings.")
                        }
                        if (report == null || issue != null) {
                            if (report != null && issue != null) Text(issue)
                        }
                    }
                }
            }
            items(active.sortedWith(compareByDescending<ProtectionIncident> { it.id == selectedId }
                .thenByDescending { it.firstSeen }), key = { it.id }) { incident ->
                ShadedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(incident.drive, style = MaterialTheme.typography.titleSmall)
                        if (incident.storage.isNotEmpty()) MetricLabel(incident.storage.joinToString())
                        Text(protectionRisk(incident.risk),
                            color = if (incident.risk == "high") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        if (incident.acknowledged) MetricLabel("Warning ignored")
                        if (!incident.active) MetricLabel("Recorded incident")
                        when (incident.shutdownState) {
                            "requested" -> MetricLabel(if (demo) "Simulated shutdown request" else "Orderly shutdown requested")
                            "dispatch_unconfirmed" -> MetricLabel("Shutdown request unconfirmed")
                            "deferred" -> MetricLabel("Shutdown deferred")
                            "pending" -> if (!incident.acknowledged && incident.active && incident.shutdownAt != null) {
                                val remaining = (incident.shutdownAt - now).coerceAtLeast(0L)
                                if (issue != null) MetricLabel("Shutdown status could not be refreshed")
                                else if (remaining > 0) MetricLabel("Shutdown in ${remaining / 60}m ${remaining % 60}s")
                                else MetricLabel("Checking shutdown status")
                            }
                        }
                        MotionTextButton(onClick = { expanded = if (expanded == incident.id) null else incident.id }) {
                            Text(if (expanded == incident.id) "Hide details" else "Advanced details")
                        }
                        if (expanded == incident.id) {
                            if (incident.detail.isNotBlank()) Text(incident.detail)
                            if (incident.shutdownReason.isNotBlank()) MetricLabel(incident.shutdownReason)
                        }
                        if (incident.active && canAuthorize) {
                            MotionTextButton(enabled = !busy, onClick = {
                                review = Review(if (incident.acknowledged) ProtectionAction.Restore else ProtectionAction.Acknowledge, incident)
                            }) {
                                Text(when {
                                    incident.acknowledged -> "Restore protection"
                                    incident.shutdownState in setOf("pending", "deferred") -> "Cancel shutdown and ignore"
                                    else -> "Ignore warning"
                                })
                            }
                        }
                    }
                }
            }
            if (report?.devices.orEmpty().isNotEmpty()) item { SectionTitle("Monitored drives") }
            items(report?.devices.orEmpty()) { drive ->
                ShadedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(drive.model)
                        if (drive.storage.isNotEmpty()) MetricLabel(drive.storage.joinToString())
                        MetricLabel(listOfNotNull(protectionRisk(drive.risk), drive.temperature?.let { "${formatNumber(it)} °C" }).joinToString(" · "))
                        if (!drive.present) MetricLabel("Drive is offline")
                        if (drive.reason.isNotBlank() || drive.detail.isNotBlank()) {
                            var details by rememberSaveable(drive.id) { mutableStateOf(false) }
                            MotionTextButton(onClick = { details = !details }) {
                                Text(if (details) "Hide details" else "Advanced details")
                            }
                            if (details) {
                                if (drive.detail.isNotBlank()) Text(drive.detail)
                                else MetricLabel(when (drive.reason) {
                                    "sleeping" -> "Drive is in standby"
                                    "unsupported" -> "SMART is unsupported for this drive"
                                    "permission_denied" -> "The collector could not access this drive"
                                    "identity_unavailable", "identity_unverified" -> "The physical drive identity could not be verified"
                                    else -> "A recent drive reading could not be verified"
                                })
                            }
                        }
                    }
                }
            }
        }
    }
    review?.let { selected ->
        NexoraDialog(onDismissRequest = { review = null }, title = { Text(selected.action.label) },
            text = { Text(when (selected.action) {
                ProtectionAction.Enable -> "A confirmed high-risk drive failure can shut down this server after the countdown."
                ProtectionAction.Disable -> "Drive monitoring stays active. Automatic protective shutdowns will be disabled."
                ProtectionAction.Acknowledge -> "Continuing to use this drive may result in data loss. Ignoring this incident cancels its pending shutdown when possible."
                ProtectionAction.Restore -> "This clears the acknowledgement. Previously attempted shutdowns stay recorded."
            }) },
            dismissButton = { MotionTextButton(onClick = { review = null }) { Text("Cancel") } },
            confirmButton = {
                PrimaryButton(onClick = {
                    review = null
                    control(selected.action, selected.incident?.id)
                }, enabled = canAuthorize && !busy) { Text("Confirm") }
            })
    }
}

@Composable
internal fun ProtectionDemoScreen(modifier: Modifier = Modifier) {
    var enabled by rememberSaveable { mutableStateOf(false) }
    var ignored by rememberSaveable { mutableStateOf(false) }
    val firstSeen = rememberSaveable { System.currentTimeMillis() / 1000 }
    var observedAt by rememberSaveable { mutableLongStateOf(firstSeen) }
    var shutdownAt by rememberSaveable { mutableStateOf<Long?>(null) }
    var requested by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(shutdownAt) {
        val deadline = shutdownAt ?: return@LaunchedEffect
        delay((deadline * 1000 - System.currentTimeMillis()).coerceAtLeast(0))
        requested = true
        shutdownAt = null
    }
    val phase = when {
        ignored -> "acknowledged"
        requested -> "requested"
        shutdownAt != null -> "pending"
        else -> ""
    }
    val example = ProtectionIncident("0123456789abcdef", "example", "Example RAID member", listOf("Example storage"),
        "high", "Simulated SMART failure. Inspect and replace the affected drive.", firstSeen, ignored,
        shutdownAt, phase, true)
    ProtectionScreen(ProtectionReport(enabled, observedAt, 120, listOf(example), listOf(
        ProtectionDrive("example", "Example RAID member", listOf("Example storage"), "high", 34.0),
        ProtectionDrive("example-two", "Example OS SSD", listOf("OS Drive"), "healthy", 29.0))),
        issue = null, busy = false, canAuthorize = true, selectedId = null, refresh = {},
        control = { action, _ ->
            observedAt = System.currentTimeMillis() / 1000
            when (action) {
                ProtectionAction.Enable -> enabled = true
                ProtectionAction.Disable -> enabled = false
                ProtectionAction.Acknowledge -> ignored = true
                ProtectionAction.Restore -> ignored = false
            }
            shutdownAt = (observedAt + 120).takeIf { enabled && !ignored && !requested }
        }, modifier = modifier, demo = true)
}
