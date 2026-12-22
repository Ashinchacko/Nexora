package io.nexora.mock.updates

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.backup.BackupAdministratorDialog
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraShape
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.SectionTitle
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import io.nexora.mock.monitoring.MonitorPanel
import java.time.Instant
import kotlinx.coroutines.delay

private enum class UpdatesPage { Overview, Packages, Announcements, Announcement, History, Result, Security }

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
    val active = job?.takeIf { it.status == UpdateJobStatus.Active }
    val online = state.connection == UpdateConnection.Online
    val pending = snapshot?.takeIf { it.checkedAt != null }?.packages.orEmpty()
    val notices = snapshot?.announcements.orEmpty()
    val newsNeedsManualCheck = snapshot?.announcementsAvailable != true || snapshot.announcementsStale
    val reviewRequired = newsNeedsManualCheck || notices.any(UpdateAnnouncement::requiresReview)
    val featuredNotice = notices.firstOrNull(UpdateAnnouncement::requiresReview) ?: notices.firstOrNull()
    val finished = remember(job, state.history) { state.finishedUpdates() }
    var page by rememberSaveable { mutableStateOf(UpdatesPage.Overview) }
    var parentPage by rememberSaveable { mutableStateOf(UpdatesPage.Overview) }
    var direction by remember { mutableStateOf(1) }
    var selection by rememberSaveable { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var reviewed by remember(notices, newsNeedsManualCheck) { mutableStateOf(false) }
    val scroll = rememberLazyListState()
    fun open(next: UpdatesPage, key: String? = null) {
        parentPage = page
        direction = 1
        selection = key
        page = next
    }
    fun back() {
        direction = -1
        page = when (page) {
            UpdatesPage.Announcement -> UpdatesPage.Announcements
            UpdatesPage.Result -> parentPage
            else -> UpdatesPage.Overview
        }
    }
    BackHandler(page != UpdatesPage.Overview) { back() }

    MotionDestination(page, direction, modifier.fillMaxSize()) {
        when (page) {
            UpdatesPage.Overview -> PullToRefreshBox(
                isRefreshing = state.checking, onRefresh = { if (online && !state.checking) onRefresh() },
                modifier = Modifier.fillMaxSize(),
            ) {
                LazyColumn(state = scroll, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item {
                        if (active != null) {
                            UpdateProgressCard(active, online && state.jobError == null)
                        } else {
                            UpdateOverview(state, pending.isNotEmpty(), onSshSetup) {
                                reviewed = false
                                confirm = true
                            }
                        }
                    }
                    state.connection.notice?.let { message -> item { MetricLabel(message) } }
                    state.checkError?.let { message -> item { MetricLabel(message) } }
                    if (snapshot?.checkedAt != null && (!online || state.checkError != null)) {
                        item { MetricLabel("Showing the last successful package check.") }
                    }
                    state.jobError?.let { message -> item { MetricLabel(message) } }
                    if (state.authorizing) item { MetricLabel("Authenticating administrator…") }
                    if (state.jobBusy && active == null) item { MetricLabel("Another package operation is running.") }
                    active?.prompt?.let { prompt ->
                        item(key = prompt.id) { UpgradePromptPanel(prompt, online && state.jobError == null && !state.authorizing, onRespond) }
                    }
                    if (notices.isNotEmpty() || snapshot != null && newsNeedsManualCheck) {
                        item {
                            UpdateLinkCard(if (reviewRequired) UpdateMark.Warning else UpdateMark.Info,
                                if (reviewRequired) "Review before updating" else "Arch Linux announcements",
                                featuredNotice?.title ?: "Check Arch Linux announcements",
                                if (newsNeedsManualCheck) "Announcement feed unavailable or out of date" else null,
                                onClick = { open(UpdatesPage.Announcements) })
                        }
                    }
                    if (pending.isNotEmpty()) item { PackagesCard(pending) { open(UpdatesPage.Packages) } }
                    finished.firstOrNull()?.let { last ->
                        item {
                            val end = last.finishedAt
                            val subtitle = end?.let {
                                "${updateDate(it, Instant.now())} · ${updateDuration(last.startedAt, it)}"
                            }
                            UpdateLinkCard(last.resultMark, "Last update", last.resultLabel, subtitle, secondary = false,
                                onClick = { open(UpdatesPage.Result, last.id) })
                        }
                    }
                    if (job?.status == UpdateJobStatus.Completed && job.rebootRecommended) item {
                        MotionOutlinedButton(onClick = onPower, enabled = online, modifier = Modifier.fillMaxWidth()) {
                            Text("Restart recommended")
                        }
                    }
                    item { SecurityIndicator(snapshot) { open(UpdatesPage.Security) } }
                }
            }
            UpdatesPage.Packages -> PackageList(pending)
            UpdatesPage.Announcements -> AnnouncementsPage(snapshot) { open(UpdatesPage.Announcement, it.url) }
            UpdatesPage.Announcement -> AnnouncementPage(notices.firstOrNull { it.url == selection })
            UpdatesPage.History -> UpdateHistory(finished) { open(UpdatesPage.Result, it.id) }
            UpdatesPage.Result -> UpdateResult(finished.firstOrNull { it.id == selection },
                showHistory = if (parentPage == UpdatesPage.Overview && finished.size > 1) {
                    { open(UpdatesPage.History) }
                } else null)
            UpdatesPage.Security -> SecurityDetails(snapshot)
        }
    }

    if (confirm) UpdateConfirmation(
        state.canStart && online && active == null && !state.jobBusy, restorePointAvailable,
        newsNeedsManualCheck, reviewRequired, reviewed, { reviewed = it }, { confirm = false },
        onReview = {
            confirm = false
            open(UpdatesPage.Announcements)
        },
        onStart = {
            confirm = false
            onStart(restorePointAvailable)
        },
    )
    if (state.awaitingPassword) BackupAdministratorDialog(sshAccount, onPassword, purpose = "system upgrade")
}

@Composable
private fun UpdateOverview(state: SystemUpdatesState, hasPackages: Boolean, onSshSetup: () -> Unit, onUpdate: () -> Unit) {
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(state.snapshot?.checkedAt) {
        while (true) {
            now = Instant.now()
            delay(30_000)
        }
    }
    ShadedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                UpdateIcon(UpdateMark.Download, Modifier.size(42.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(state.overviewTitle(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() })
                    MetricLabel(updateCheckedLabel(state.snapshot?.checkedAt, now))
                }
            }
            if (hasPackages) {
                if (!state.sshConfigured) {
                    MotionOutlinedButton(onClick = onSshSetup, modifier = Modifier.fillMaxWidth(),
                        enabled = state.connection == UpdateConnection.Online) { Text("Set up SSH") }
                } else {
                    PrimaryButton(onUpdate, Modifier.fillMaxWidth(), enabled = state.canStart &&
                        state.connection == UpdateConnection.Online && !state.checking && !state.jobBusy) {
                        Text("Update system", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateProgressCard(job: UpdateJob, reportLive: Boolean) {
    var expanded by rememberSaveable(job.id) { mutableStateOf(false) }
    var elapsedAt by remember(job.id) { mutableStateOf<Instant?>(null) }
    LaunchedEffect(job.id, reportLive) {
        while (reportLive) {
            elapsedAt = Instant.now()
            delay(1_000)
        }
    }
    ShadedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                UpdateIcon(UpdateMark.Download, Modifier.size(38.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (reportLive) "Updating system" else "Last known update state", style = MaterialTheme.typography.titleLarge)
                    MetricLabel(if (job.prompt != null) "Administrator response required" else job.stage ?: "Waiting for the server")
                }
            }
            if (reportLive) LinearProgressIndicator(Modifier.fillMaxWidth())
            else MetricLabel("Reconnect to refresh update progress.")
            elapsedAt?.let {
                MetricLabel("${if (reportLive) "Elapsed" else "Last observed elapsed"} ${updateDuration(job.startedAt, it)}")
            }
            MotionTextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide details" else "Show details") }
            AnimatedVisibility(expanded) { UpdateTechnicalDetails(job, latestLogsOnly = true) }
        }
    }
}

@Composable
private fun PackagesCard(packages: List<UpdatePackage>, onViewAll: () -> Unit) {
    ShadedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp).padding(top = 14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Packages", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                Box(Modifier.background(MaterialTheme.colorScheme.surfaceVariant, NexoraShape.Small)
                    .padding(horizontal = 8.dp, vertical = 3.dp)) {
                    Text(packages.size.toString(), style = MaterialTheme.typography.labelMedium)
                }
            }
            packages.take(3).forEach { item ->
                PackageRow(item)
                UpdateDivider()
            }
            UpdateLinkRow("View all packages", onViewAll)
        }
    }
}

@Composable
private fun SecurityIndicator(snapshot: UpdateSnapshot?, onClick: () -> Unit) {
    val status = snapshot.securitySummary()
    if (status.warning) {
        UpdateLinkCard(UpdateMark.Warning, status.title, "View security advisories", onClick = onClick)
    } else if (status.hasDetails) {
        UpdateLinkRow(status.title, onClick, mark = UpdateMark.Info)
    } else {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            UpdateIcon(UpdateMark.Info, Modifier.size(18.dp))
            MetricLabel(status.title)
        }
    }
}

@Composable
private fun UpdateConfirmation(
    canStart: Boolean, restorePoint: Boolean, newsNeedsManualCheck: Boolean, reviewRequired: Boolean,
    reviewed: Boolean, onReviewed: (Boolean) -> Unit, onDismiss: () -> Unit, onReview: () -> Unit, onStart: () -> Unit,
) {
    NexoraDialog(
        onDismissRequest = onDismiss, title = { Text("Update system?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Nexora will perform a full Arch Linux system upgrade. Some services may be temporarily unavailable, and a reboot may be required afterward.")
                Text("The update continues if your phone disconnects. Some upgrades may require administrator input.")
                if (restorePoint) Text("The server will verify a restore point before and after the upgrade.")
                if (reviewRequired) {
                    MotionTextButton(onClick = onReview) {
                        Text(if (newsNeedsManualCheck) "Check Arch Linux news" else "Review Arch Linux announcements")
                    }
                    Row(Modifier.toggleable(value = reviewed, role = Role.Checkbox, onValueChange = onReviewed)
                        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Checkbox(checked = reviewed, onCheckedChange = null)
                        Text("I reviewed Arch Linux news for instructions that apply to this server.")
                    }
                }
            }
        },
        confirmButton = { MotionTextButton(onClick = onStart, enabled = canStart && (!reviewRequired || reviewed)) { Text("Update system") } },
        dismissButton = { MotionTextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun UpdateLinkCard(
    mark: UpdateMark, title: String, subtitle: String, detail: String? = null, secondary: Boolean = true, onClick: () -> Unit,
) {
    ShadedCard(onClick, Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            UpdateIcon(mark, Modifier.size(26.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall,
                    color = if (secondary) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                detail?.let { MetricLabel(it) }
            }
            UpdateChevron()
        }
    }
}

@Composable
internal fun UpdateLinkRow(label: String, onClick: () -> Unit, mark: UpdateMark? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = if (mark == null) 2.dp else 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        mark?.let { UpdateIcon(it, Modifier.size(18.dp)) }
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        UpdateChevron()
    }
}

@Composable
private fun UpdateChevron() {
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    DashIcon(DashGlyph.Arrow, MaterialTheme.colorScheme.onSurface, Modifier.size(18.dp).rotate(if (rtl) 180f else 0f))
}

@Composable
internal fun UpdateDivider() { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant) }

internal enum class UpdateMark(val path: String) {
    Download("M12 6 V17 M8 13 L12 17 L16 13"),
    Warning("M12 7 V12 M12 16 V16.2"),
    Check("M7.5 12 L10.5 15 L16.5 9"),
    Info("M12 7.5 V7.7 M12 11 V16.5"),
}

internal val UpdateJob.resultMark
    get() = if (status == UpdateJobStatus.Completed && detail == null) UpdateMark.Check else UpdateMark.Warning

@Composable
private fun UpdateIcon(mark: UpdateMark, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.onSurface
    val path = remember(mark) { PathParser().parsePathString(mark.path).toPath() }
    Canvas(modifier) {
        val scale = size.minDimension / 24f
        val stroke = Stroke(width = 1.55f * scale, cap = StrokeCap.Round)
        drawCircle(color, radius = 10.5f * scale, style = stroke)
        withTransform({ scale(scale, scale, Offset.Zero) }) {
            drawPath(path, color, style = Stroke(width = 1.55f, cap = StrokeCap.Round))
        }
    }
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

private val UpdateConnection.notice: String?
    get() = when (this) {
        UpdateConnection.Online -> null
        UpdateConnection.Offline -> "Connection lost"
        UpdateConnection.Reconnecting -> "Reconnecting…"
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
