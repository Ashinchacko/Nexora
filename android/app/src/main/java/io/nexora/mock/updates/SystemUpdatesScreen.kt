package io.nexora.mock.updates

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.nexora.mock.backup.BackupAdministratorDialog
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.SectionTitle
import io.nexora.mock.monitoring.InfoList
import io.nexora.mock.monitoring.MonitorPanel
import io.nexora.mock.monitoring.stampLabel
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SystemUpdatesScreen(
    state: SystemUpdatesState,
    onRefresh: () -> Unit,
    onStart: (Boolean) -> Unit,
    onRespond: (String, String) -> Unit,
    onSshSetup: () -> Unit,
    onPower: () -> Unit,
    modifier: Modifier = Modifier,
    restorePointAvailable: Boolean = false,
    sshAccount: String? = null,
    onPassword: (CharArray?) -> Unit,
) {
    val snapshot = state.snapshot
    val job = state.job
    val active = job?.status == UpdateJobStatus.Active
    val online = state.connection == UpdateConnection.Online
    val canStart = state.canStart && online && !active && !state.jobBusy
    val notices = snapshot?.announcements.orEmpty()
    val newsNeedsManualCheck = snapshot?.announcementsAvailable != true || snapshot.announcementsStale
    val reviewRequired = newsNeedsManualCheck || notices.any { it.requiresReview }
    val refreshAllowed = online && !state.checking
    var confirm by remember { mutableStateOf(false) }
    var reviewed by remember(notices, newsNeedsManualCheck) { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var openError by remember { mutableStateOf(false) }
    var securitySection by remember { mutableStateOf<SecuritySection?>(null) }
    val uriHandler = LocalUriHandler.current
    fun refresh() { if (refreshAllowed) onRefresh() }
    fun openNotice(notice: UpdateAnnouncement) {
        openError = runCatching { uriHandler.openUri(notice.url) }.isFailure
    }
    val selectedSection = securitySection
    if (selectedSection != null) {
        BackHandler { securitySection = null }
        SecurityDetails(snapshot, selectedSection, modifier) { securitySection = null }
        return
    }
    PullToRefreshBox(isRefreshing = state.checking, onRefresh = ::refresh, modifier = modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { SectionTitle("System updates") }
                    MotionTextButton(onClick = ::refresh, enabled = refreshAllowed) { Text("Refresh") }
                }
            }
            state.connection.notice?.let { notice -> item { MetricLabel(notice) } }
            state.checkError?.let { message -> item { MetricLabel(message) } }
            if (state.checking) item { MetricLabel("Checking for updates…") }
            if (snapshot?.checkedAt != null && (!online || state.checkError != null)) {
                item { MetricLabel("Showing the last successful package check.") }
            }
            item {
                InfoList("Package updates", buildList {
                    add("Available updates" to (snapshot?.takeIf { it.checkedAt != null }?.packages?.size?.toString()
                        ?: "Unavailable"))
                    add("Last checked" to (snapshot?.checkedAt?.let(stampLabel::format) ?: "Unavailable"))
                })
            }
            item {
                MonitorPanel {
                    SectionTitle("Security")
                    MotionTextButton(onClick = { securitySection = SecuritySection.Fixes }) {
                        Text("Security updates · ${snapshot?.securityCount ?: "Unavailable"}")
                    }
                    MotionTextButton(onClick = { securitySection = SecuritySection.Unfixed }) {
                        Text("Vulnerable packages without an available fix · ${snapshot?.unfixedSecurityCount ?: "Unavailable"}")
                    }
                    snapshot?.unknownVulnerabilities?.takeIf { it.isNotEmpty() }?.let {
                        MotionTextButton(onClick = { securitySection = SecuritySection.Unknown }) {
                            Text("Fix availability unverified · ${it.size}")
                        }
                    }
                    snapshot?.securityCheckedAt?.let { MetricLabel("Advisories checked ${stampLabel.format(it)}") }
                    if (snapshot?.securityStale == true) MetricLabel("Showing the last successful security check.")
                }
            }
            if (snapshot != null && snapshot.checkedAt != null && snapshot.packages.isEmpty() && online &&
                state.checkError == null && !state.checking) {
                item { MetricLabel("Your system is up to date.") }
            }
            if (snapshot != null && !snapshot.announcementsAvailable) {
                item { MetricLabel("Arch Linux announcements are unavailable.") }
            }
            if (notices.isNotEmpty() || snapshot?.announcementsCheckedAt != null) item {
                MonitorPanel {
                    SectionTitle("Arch Linux announcements")
                    snapshot?.announcementsCheckedAt?.let { MetricLabel("Checked ${stampLabel.format(it)}") }
                    if (snapshot?.announcementsStale == true) MetricLabel("Showing the last successful announcement check.")
                    notices.forEach { notice ->
                        Text(notice.title, style = MaterialTheme.typography.bodyMedium)
                        notice.publishedAt?.let { MetricLabel(stampLabel.format(it)) }
                        if (notice.requiresReview) MetricLabel("Review before upgrading. Manual intervention may be required.")
                        MotionTextButton(onClick = { openNotice(notice) }) { Text("Read announcement") }
                    }
                    if (openError) MetricLabel("Unable to open the announcement.")
                }
            }
            if (job != null) item {
                UpgradeStatus(job, reportLive = online)
            }
            state.jobError?.let { message -> item { MetricLabel(message) } }
            if (state.authorizing) item { MetricLabel("Authenticating administrator") }
            job?.prompt?.let { prompt ->
                item(key = prompt.id) {
                    UpgradePromptPanel(prompt, online && !state.authorizing, onRespond)
                }
            }
            item {
                when {
                    active -> Unit
                    !state.sshConfigured -> MotionOutlinedButton(onClick = onSshSetup, modifier = Modifier.fillMaxWidth(),
                        enabled = online) { Text("Set up SSH") }
                    else -> PrimaryButton(onClick = { reviewed = false; confirm = true }, modifier = Modifier.fillMaxWidth(),
                        enabled = canStart) { Text("Update system") }
                }
            }
            if (job?.status == UpdateJobStatus.Completed && job.rebootRecommended) item {
                MotionOutlinedButton(onClick = onPower, modifier = Modifier.fillMaxWidth(), enabled = online) {
                    Text("Restart recommended")
                }
            }
            if (snapshot?.packages?.isNotEmpty() == true) {
                item { SectionTitle("Packages") }
                items(snapshot.packages, key = { it.name }) { PackageUpdate(it) }
            }
            if (state.history.isNotEmpty()) item {
                MonitorPanel {
                    MotionTextButton(onClick = { showHistory = !showHistory }) {
                        Text(if (showHistory) "Hide update history" else "Show update history")
                    }
                    if (showHistory) state.history.forEach { entry ->
                        HorizontalDivider()
                        UpgradeDetails(entry, includeResult = true)
                    }
                }
            }
        }
    }
    if (confirm) NexoraDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Update system?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Nexora will perform a full Arch Linux system upgrade. Some services may temporarily become unavailable, and a reboot may be required afterward.")
                Text("Updates will continue on the server if your phone disconnects.")
                Text("Some upgrades may require administrator input.")
                if (restorePointAvailable) {
                    Text("The server will verify a restore point before and after the upgrade.")
                }
                if (newsNeedsManualCheck) {
                    Text("Check Arch Linux news for current manual-intervention notices.")
                    MotionTextButton(onClick = {
                        openError = runCatching { uriHandler.openUri("https://archlinux.org/news/") }.isFailure
                    }) { Text("Open Arch Linux news") }
                    if (openError) MetricLabel("Unable to open Arch Linux news.")
                }
                if (reviewRequired) {
                    Row(
                        Modifier.toggleable(value = reviewed, role = Role.Checkbox, onValueChange = { reviewed = it })
                            .heightIn(min = 48.dp)
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(checked = reviewed, onCheckedChange = null)
                        Text("I reviewed the applicable Arch Linux manual-intervention announcements.")
                    }
                }
                state.jobError?.let { MetricLabel(it) }
            }
        },
        confirmButton = {
            MotionTextButton(enabled = canStart && (!reviewRequired || reviewed), onClick = {
                confirm = false
                onStart(restorePointAvailable)
            }) { Text("Update system") }
        },
        dismissButton = { MotionTextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
    if (state.awaitingPassword) BackupAdministratorDialog(sshAccount, onPassword, purpose = "system upgrade")
}

@Composable
private fun UpgradePromptPanel(prompt: UpdatePrompt, enabled: Boolean, onRespond: (String, String) -> Unit) {
    var selection by remember(prompt.id) { mutableStateOf("") }
    MonitorPanel {
        SectionTitle("Administrator response required")
        Text(prompt.text)
        if (prompt.selection) {
            OutlinedTextField(selection, { value ->
                if (value.length <= 120 && value.all { it in "0123456789 ,-^" }) selection = value
            }, singleLine = true, label = { Text("Package selection") }, enabled = enabled)
            MotionTextButton(onClick = { onRespond(prompt.id, selection.trim()) },
                enabled = enabled && selection.isNotBlank()) { Text("Submit selection") }
        } else {
            Row {
                MotionTextButton(onClick = { onRespond(prompt.id, "y") }, enabled = enabled) { Text("Yes") }
                MotionTextButton(onClick = { onRespond(prompt.id, "n") }, enabled = enabled) { Text("No") }
                if (prompt.text.endsWith("/a]", ignoreCase = true)) {
                    MotionTextButton(onClick = { onRespond(prompt.id, "a") }, enabled = enabled) { Text("All") }
                }
            }
        }
        if (prompt.selection) MotionTextButton(onClick = { onRespond(prompt.id, "") }, enabled = enabled) {
            Text("Use displayed default")
        }
    }
}

private enum class SecuritySection(val title: String) {
    Fixes("Security updates"),
    Unfixed("Vulnerable packages without an available fix"),
    Unknown("Fix availability unverified"),
}

@Composable
private fun SecurityDetails(
    snapshot: UpdateSnapshot?, section: SecuritySection, modifier: Modifier, onBack: () -> Unit,
) {
    val vulnerabilities = when (section) {
        SecuritySection.Fixes -> snapshot?.fixedVulnerabilities
        SecuritySection.Unfixed -> snapshot?.unfixedVulnerabilities
        SecuritySection.Unknown -> snapshot?.unknownVulnerabilities
    }.orEmpty()
    val count = when (section) {
        SecuritySection.Fixes -> snapshot?.securityCount
        SecuritySection.Unfixed -> snapshot?.unfixedSecurityCount
        SecuritySection.Unknown -> snapshot?.unknownVulnerabilities?.size
    }
    val uriHandler = LocalUriHandler.current
    var openError by remember { mutableStateOf(false) }
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionTitle(section.title) }
                MotionTextButton(onClick = onBack) { Text("Back") }
            }
        }
        if (snapshot?.securityStale == true) item { MetricLabel("Showing the last successful security check.") }
        if (vulnerabilities.isEmpty()) item {
            MetricLabel(if (count == 0) "No packages reported in this category." else "Security details are unavailable.")
        }
        items(vulnerabilities, key = UpdateVulnerability::name) { entry ->
            MonitorPanel {
                Text(entry.name, style = MaterialTheme.typography.titleSmall)
                entry.installedVersion?.let { MetricLabel("Installed · $it") }
                entry.fixedVersion?.let { MetricLabel("Fixed version · $it") }
                entry.severity?.let { MetricLabel("Severity · $it") }
                if (entry.cves.isNotEmpty()) MetricLabel(entry.cves.joinToString(" · "))
                entry.advisoryUrl?.let { url ->
                    MotionTextButton(onClick = {
                        openError = runCatching { uriHandler.openUri(url) }.isFailure
                    }) { Text("Open Arch advisory") }
                }
            }
        }
        if (openError) item { MetricLabel("Unable to open the Arch advisory.") }
        item { MetricLabel("Arch advisories cover supported repository packages. AUR, third-party and container packages can be outside their coverage.") }
    }
}

@Composable
private fun PackageUpdate(update: UpdatePackage) {
    var details by remember(update) { mutableStateOf(false) }
    MonitorPanel {
        Text(update.name, style = MaterialTheme.typography.titleSmall)
        MetricLabel("${update.installedVersion} → ${update.availableVersion}")
        if (update.security) MetricLabel(update.severity?.let { "Security fix · $it" } ?: "Security fix")
        if (update.cves.isNotEmpty()) {
            MotionTextButton(onClick = { details = !details }) { Text(if (details) "Hide advisory details" else "Advisory details") }
            if (details) update.cves.forEach { MetricLabel(it) }
        }
    }
}

@Composable
private fun UpgradeStatus(job: UpdateJob, reportLive: Boolean) {
    var showLogs by remember(job.id) { mutableStateOf(false) }
    MonitorPanel {
        SectionTitle(if (job.status == UpdateJobStatus.Active && !reportLive) "Last known upgrade state" else job.status.label)
        if (job.status == UpdateJobStatus.Active && reportLive) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (job.status == UpdateJobStatus.Active && !reportLive) MetricLabel("Progress is stale. Reconnect to check the upgrade.")
        UpgradeDetails(job, countElapsed = reportLive && job.status == UpdateJobStatus.Active)
        if (job.logs.isNotEmpty()) {
            MotionTextButton(onClick = { showLogs = !showLogs }) {
                Text(if (showLogs) "Hide update logs" else "Show update logs")
            }
            if (showLogs) job.logs.forEach { MetricLabel(it) }
        }
    }
}

@Composable
private fun UpgradeDetails(job: UpdateJob, countElapsed: Boolean = false, includeResult: Boolean = false) {
    var now by remember(job.id) { mutableStateOf(Instant.now()) }
    LaunchedEffect(job.id, countElapsed) {
        while (countElapsed) {
            now = Instant.now()
            delay(1_000)
        }
    }
    val end = job.finishedAt ?: now.takeIf { countElapsed }
    if (includeResult) Text(job.status.label, style = MaterialTheme.typography.bodyMedium)
    MetricLabel("Started ${stampLabel.format(job.startedAt)}")
    job.stage?.let { MetricLabel(it) }
    end?.let {
        val elapsed = Duration.between(job.startedAt, it).seconds.coerceAtLeast(0)
        MetricLabel("Elapsed ${elapsed / 60} min ${elapsed % 60} sec")
    }
    job.finishedAt?.let { MetricLabel("Finished ${stampLabel.format(it)}") }
    job.updatedPackages?.let { MetricLabel("$it packages updated") }
    job.packageChanges.take(12).forEach { MetricLabel(it) }
    if (job.packageChanges.size > 12) MetricLabel("${job.packageChanges.size - 12} additional package changes")
    job.exitStatus?.let { MetricLabel("Exit status $it") }
    job.detail?.let { MetricLabel(it) }
    if (job.rebootRecommended) MetricLabel("Restart recommended")
    if (job.status == UpdateJobStatus.Failed || job.status == UpdateJobStatus.Interrupted) {
        MetricLabel("If repository databases were synchronized, complete a full upgrade before installing other packages.")
    }
}

private val UpdateConnection.notice: String?
    get() = when (this) {
        UpdateConnection.Online -> null
        UpdateConnection.Offline -> "Connection lost"
        UpdateConnection.Reconnecting -> "Reconnecting…"
    }

private val UpdateJobStatus.label: String
    get() = when (this) {
        UpdateJobStatus.Active -> "Updating system"
        UpdateJobStatus.Completed -> "Update completed successfully"
        UpdateJobStatus.Failed -> "Update failed"
        UpdateJobStatus.Interrupted -> "Update interrupted"
        UpdateJobStatus.Unknown -> "Result unknown"
    }

internal fun SystemUpdatesState.homeNotice(): Pair<String, String>? {
    if (job?.status == UpdateJobStatus.Active) {
        return if (connection == UpdateConnection.Online && jobError == null) {
            "Updating system" to (job.stage ?: "Preparing update")
        } else {
            "System update status unavailable" to (connection.notice ?: "View last known state")
        }
    }
    if (connection != UpdateConnection.Online || checkError != null) {
        return "Update check unavailable" to (connection.notice ?: checkError.orEmpty())
    }
    if (checking) return "Checking for updates" to "Open System updates"
    val lastCheck = snapshot?.takeIf { it.checkedAt != null }
        ?: return "Update status unavailable" to "Open System updates"
    if (lastCheck.packages.isEmpty()) return null
    return "${lastCheck.packages.size} updates available" to
        (lastCheck.securityCount?.let { "$it security updates" } ?: "Security status unavailable")
}
