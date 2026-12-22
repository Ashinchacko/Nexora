package io.nexora.mock.updates

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.SectionTitle
import io.nexora.mock.monitoring.stampLabel

@Composable
internal fun PackageRow(entry: UpdatePackage, showAdvisory: Boolean = false) {
    Column(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(entry.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        MetricLabel("${entry.installedVersion} → ${entry.availableVersion}")
        if (showAdvisory && entry.security) {
            val severity = entry.severity?.let { " · $it" }.orEmpty()
            MetricLabel("Security fix$severity")
            if (entry.cves.isNotEmpty()) MetricLabel(entry.cves.joinToString(" · "))
        }
    }
}

@Composable
internal fun PackageList(packages: List<UpdatePackage>) {
    var query by rememberSaveable { mutableStateOf("") }
    val matches = remember(packages, query) { packages.searchUpdates(query) }
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DetailHeading("Packages", "${packages.size} available")
        NexoraSearchBar(query, { query = it }, prompt = "Search packages")
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
            if (matches.isEmpty()) item {
                MetricLabel(if (query.isBlank()) "No available packages" else "No packages match your search")
            }
            items(matches, key = UpdatePackage::name) { entry ->
                PackageRow(entry, showAdvisory = true)
                UpdateDivider()
            }
        }
    }
}

@Composable
internal fun AnnouncementsPage(snapshot: UpdateSnapshot?, onOpen: (UpdateAnnouncement) -> Unit) {
    val notices = snapshot?.announcements.orEmpty()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { DetailHeading("Arch Linux announcements", "Review each notice to decide whether it applies to this server.") }
        if (snapshot?.announcementsAvailable != true || snapshot.announcementsStale) item {
            MetricLabel(if (snapshot?.announcementsStale == true) "Showing the last successful announcement check."
                else "The announcement feed is unavailable.")
            OfficialUpdateLink("Open Arch Linux news", "https://archlinux.org/news/")
        }
        items(notices, key = UpdateAnnouncement::url) { notice ->
            UpdateLinkCard(if (notice.requiresReview) UpdateMark.Warning else UpdateMark.Info, notice.title,
                if (notice.requiresReview) "May require manual steps" else "Arch Linux announcement",
                notice.publishedAt?.let { stampLabel.format(it) }, onClick = { onOpen(notice) })
        }
    }
}

@Composable
internal fun AnnouncementPage(notice: UpdateAnnouncement?) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (notice == null) item { DetailHeading("Announcement unavailable") }
        else item {
            DetailHeading(notice.title, notice.publishedAt?.let { stampLabel.format(it) })
            if (notice.requiresReview) {
                Text("This announcement may require manual steps. Check the affected packages and versions before proceeding.",
                    Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium)
            }
            OfficialUpdateLink("Read full Arch Linux announcement", notice.url)
        }
    }
}

@Composable
internal fun UpdateHistory(history: List<UpdateJob>, onOpen: (UpdateJob) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { DetailHeading("Update history") }
        items(history, key = UpdateJob::id) { job ->
            UpdateLinkCard(job.resultMark, job.resultLabel, job.finishedAt?.let { stampLabel.format(it) }.orEmpty(),
                onClick = { onOpen(job) })
        }
    }
}

@Composable
internal fun UpdateResult(job: UpdateJob?, showHistory: (() -> Unit)?) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { DetailHeading("Update details", job?.resultLabel ?: "Result unavailable") }
        if (job != null) item { UpdateTechnicalDetails(job) }
        if (showHistory != null) item { UpdateLinkRow("View update history", showHistory) }
    }
}

@Composable
internal fun UpdateTechnicalDetails(job: UpdateJob, latestLogsOnly: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        MetricLabel("Started ${stampLabel.format(job.startedAt)}")
        job.finishedAt?.let {
            MetricLabel("Finished ${stampLabel.format(it)}")
            MetricLabel("Duration ${updateDuration(job.startedAt, it)}")
        }
        job.stage?.let { MetricLabel("Last reported stage · $it") }
        job.updatedPackages?.let { MetricLabel("$it packages updated") }
        job.exitStatus?.let { MetricLabel("Exit status $it") }
        job.detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (job.rebootRecommended) MetricLabel("Restart recommended")
        if (job.status in setOf(UpdateJobStatus.Failed, UpdateJobStatus.Interrupted)) {
            MetricLabel("If repository databases were synchronized, complete a full upgrade before installing other packages.")
        }
        if (job.packageChanges.isNotEmpty() && !latestLogsOnly) {
            SectionTitle("Package changes")
            job.packageChanges.forEach { MetricLabel(it) }
        }
        if (job.logs.isNotEmpty()) {
            SectionTitle(if (latestLogsOnly) "Recent update output" else "Update logs")
            val logs = if (latestLogsOnly) job.logs.takeLast(8) else job.logs
            SelectionContainer {
                Text(logs.joinToString("\n"), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
internal fun SecurityDetails(snapshot: UpdateSnapshot?) {
    val groups = listOf(
        "Security updates" to snapshot?.fixedVulnerabilities.orEmpty(),
        "Vulnerable packages without an available fix" to snapshot?.unfixedVulnerabilities.orEmpty(),
        "Fix availability unverified" to snapshot?.unknownVulnerabilities.orEmpty(),
    )
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            DetailHeading("Security advisories", snapshot.securitySummary().title)
            snapshot?.securityCheckedAt?.let { MetricLabel("Checked ${stampLabel.format(it)}") }
        }
        groups.forEach { (title, entries) ->
            if (entries.isNotEmpty()) {
                item { SectionTitle(title) }
                items(entries, key = { "$title/${it.name}" }) { entry ->
                    Column {
                        Text(entry.name, style = MaterialTheme.typography.titleSmall)
                        entry.installedVersion?.let { MetricLabel("Installed · $it") }
                        entry.fixedVersion?.let { MetricLabel("Fixed version · $it") }
                        entry.severity?.let { MetricLabel("Severity · $it") }
                        if (entry.cves.isNotEmpty()) MetricLabel(entry.cves.joinToString(" · "))
                        entry.advisoryUrl?.let { OfficialUpdateLink("Open Arch advisory", it) }
                        UpdateDivider()
                    }
                }
            }
        }
        item { MetricLabel("Arch advisories cover supported repository packages. AUR, third-party and container packages can be outside their coverage.") }
    }
}

@Composable
private fun DetailHeading(title: String, subtitle: String? = null) {
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
    subtitle?.let { MetricLabel(it) }
}

@Composable
private fun OfficialUpdateLink(label: String, url: String) {
    val uriHandler = LocalUriHandler.current
    var openError by remember(url) { mutableStateOf(false) }
    MotionTextButton(onClick = { openError = runCatching { uriHandler.openUri(url) }.isFailure }) { Text(label) }
    if (openError) MetricLabel("Unable to open the link.")
}
