package io.nexora.mock.apps.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.apps.store.AppEmptyState
import io.nexora.mock.apps.store.ApplicationIcon
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.shadedSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
private fun ImmichReleaseNotice(snapshot: DiscoverSnapshot, stale: Boolean) {
    Column(Modifier.fillMaxWidth().shadedSurface().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Immich", style = MaterialTheme.typography.titleSmall)
        val version = snapshot.version.takeIf(String::isNotEmpty)
        Text(listOfNotNull(version, "Manual update required").joinToString(" · "),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(if (stale) "Last known installation. Open Discover to verify its status."
            else "Update Immich and its supporting containers together. No newer release is approved in this catalog.",
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun LiveUpdatesScreen(
    session: String,
    serverId: String,
    repository: LiveAppsRepository,
    requestedCheck: String?,
    onCheckConsumed: () -> Unit,
    onMessage: (String) -> Unit,
    onUpdateSnapshot: (JSONObject) -> Unit,
    discover: DiscoverRepository? = null,
) {
    val scope = rememberCoroutineScope()
    var discoverStatus by remember(discover) { mutableStateOf(discover?.cached()) }
    var discoverStale by remember(discover) { mutableStateOf(discoverStatus != null) }
    LaunchedEffect(discover) {
        if (discover != null) {
            try {
                val verified = discover.status()
                if (verified.ok) {
                    discoverStatus = verified
                    discoverStale = false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                discoverStale = true
            }
        }
    }
    val installedImmich = discoverStatus?.takeIf {
        it.jobId.isNotEmpty() && it.state in setOf(DiscoverState.Ready, DiscoverState.AccessRequired, DiscoverState.Stopped)
    }
    var selectedContext by rememberSaveable { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<JSONObject?>(null) }
    var details by remember { mutableStateOf<JSONObject?>(null) }
    var launcher by remember(serverId, repository) { mutableStateOf(repository.launcher.cached(serverId)) }
    LaunchedEffect(repository, serverId) { launcher = repository.launcher.entries(serverId) }
    val statusLoad = rememberPodmanLoad(repository, session, PodmanRequest.status(), refresh, maxAgeMillis = 30_000)
    val status = statusLoad.value?.let { runCatching { PodmanStatus.decode(it) }.getOrNull() }
    val contexts = status?.takeIf(PodmanStatus::installed)?.contexts.orEmpty()
    val requestedContext = requestedCheck?.substringBefore(':')
    val requestedContainer = requestedCheck?.substringAfter(':', missingDelimiterValue = "")
        ?.takeIf(PodmanKind.Containers::validId)
    val context = contexts.firstOrNull { it.id == (requestedContext ?: selectedContext) }
        ?: contexts.firstOrNull(PodmanContext::rootless) ?: contexts.firstOrNull()
    if (context == null) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            PodmanTitle("Updates")
            installedImmich?.let { ImmichReleaseNotice(it, discoverStale) }
            PodmanLoadHint(statusLoad, { refresh++ })
            PodmanSetupHint(status)
        }
        return
    }
    val load = rememberPodmanLoad(repository, session, PodmanRequest.updates(context.id), refresh,
        maxAgeMillis = 3_000, pollMillis = 5_000)
    val items = remember(load.value, launcher) {
        load.value?.optJSONArray("items").objects().map { item ->
            if (item.string("state") == "available" && launcher.orEmpty().any { app -> requiresCoordinatedUpdate(app, item) }) {
                JSONObject(item.toString()).put("can_apply", false)
                    .put("reason", "This launcher links multiple workloads. Update them together using the deployment's documented procedure.")
            } else item
        }
    }
    val jobs = load.value?.optJSONArray("jobs").objects()
    val checking = load.value?.optBoolean("checking") == true
    val checked = load.value?.optBoolean("all_checked") == true
    val runningJob = jobs.any { it.string("state") in runningStates }
    val (manual, eligible) = items.partition(::manualUpdate)
    val upToDate = allAutomaticUpdatesCurrent(eligible, manual)
    val available = items.filter { it.string("state") == "available" }
    val immichReported = items.any { it.string("name").equals("Immich", ignoreCase = true) }
    val stale = load.value?.optBoolean("stale") == true
    LaunchedEffect(load.value, load.error, session) {
        if (load.error == null) load.value?.let(onUpdateSnapshot)
    }

    suspend fun startCheck(id: String? = null) {
        busy = true
        try {
            repository.transient(session, PodmanRequest.check(context.id, id))
        } catch (failure: Exception) {
            onMessage(podmanError(failure))
        } finally {
            busy = false
            refresh++
        }
    }

    LaunchedEffect(requestedCheck, context.id) {
        if (requestedContext == context.id) {
            selectedContext = context.id
            startCheck(requestedContainer)
            onCheckConsumed()
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item("controls") {
            PodmanTitle("Updates")
            PodmanContextPicker(contexts, context, { selectedContext = it })
            PodmanLoadHint(load, { refresh++ })
            val failure = load.value?.string("failure")
            val updateCount = load.value?.long("available_count") ?: available.size.toLong()
            if (checked || updateCount > 0) Text(
                "$updateCount update${if (updateCount == 1L) "" else "s"} available",
                style = MaterialTheme.typography.titleSmall,
            )
            val lastCheck = load.value?.long("checked_at_ms")?.takeIf { it > 0 }
            lastCheck?.let { Text("Last checked ${updatedAtLabel(it)}", style = MaterialTheme.typography.bodySmall) }
            if (stale) Text("Showing the last verified results.", style = MaterialTheme.typography.bodySmall)
            val attempted = load.value?.long("attempted_at_ms")?.takeIf { it > 0 && stale && it != lastCheck }
            attempted?.let { Text("Last attempt ${updatedAtLabel(it)}", style = MaterialTheme.typography.bodySmall) }
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            MotionTextButton({ scope.launch { startCheck() } },
                enabled = !busy && !checking && !runningJob) {
                Text(if (checking) "Checking…" else if (failure != null) "Retry" else "Refresh")
            }
        }
        if (upToDate &&
            load.error == null && load.value?.string("failure") == null && checked && !stale && !checking && !runningJob && !busy) {
            item("current") {
                AppEmptyState("You're up to date.", "All supported containers in this runtime were checked successfully.", null)
            }
        } else if (!checking && load.value != null && items.isEmpty() && jobs.isEmpty()) item("empty") {
            AppEmptyState("No update results", "Check for updates to see which containers are eligible.", null)
        }
        items(eligible.filter { it.string("state") != "up_to_date" }, key = { "eligible:${it.string("id")}" }) { item ->
            val actionable = item.optBoolean("can_apply") && item.string("state") == "available" &&
                launcher != null && item.string("id")?.let(PodmanKind.Containers::validId) == true
            UpdateCard(item, onDetails = { details = item }) {
                if (actionable) PrimaryButton({ confirming = item },
                    enabled = !busy && !stale && !checking && !runningJob && load.error == null && load.value?.string("failure") == null) { Text("Update") }
            }
        }
        if (!immichReported) installedImmich?.let { snapshot -> item("immich-release") { ImmichReleaseNotice(snapshot, discoverStale) } }
        if (manual.isNotEmpty()) item("manual-header") {
            Text("Manual updates", style = MaterialTheme.typography.titleMedium)
        }
        items(manual, key = { "manual:${it.string("id")}" }) { item -> UpdateCard(item, onDetails = { details = item }) {} }
        if (jobs.isNotEmpty()) item("jobs-header") {
            Text("Update activity", style = MaterialTheme.typography.titleMedium)
        }
        items(jobs, key = { "job:${it.string("id")}" }) { job ->
            val workload = job.string("name") ?: job.string("container_name") ?: job.string("container_id")?.take(12)
            Column(Modifier.fillMaxWidth().shadedSurface().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(workload ?: "Container update", style = MaterialTheme.typography.titleSmall)
                Text(updateStateLabel(job.string("state")), color = MaterialTheme.colorScheme.onSurfaceVariant)
                (job.string("reason") ?: job.string("error"))?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                job.optJSONArray("logs").strings().takeLast(8).forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    details?.let { item ->
        NexoraDialog(
            onDismissRequest = { details = null },
            title = { Text(item.string("name") ?: "Update details") },
            text = { UpdateTechnicalDetails(item) },
            confirmButton = { MotionTextButton({ details = null }) { Text("Done") } },
        )
    }
    val selected = confirming
    if (selected != null) {
        NexoraDialog(
            onDismissRequest = { if (!busy) confirming = null },
            title = { Text("Update ${selected.string("name") ?: "container"}?") },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    UpdateTechnicalDetails(selected)
                    Text("The application can be unavailable while its service restarts. Image rollback does not undo application data changes or database migrations.")
                }
            },
            confirmButton = {
                MotionTextButton(enabled = !busy && !stale && load.error == null && !runningJob && !checking, onClick = {
                    val id = selected.string("id") ?: return@MotionTextButton
                    val runtime = selected.string("context") ?: return@MotionTextButton
                    if (runtime != context.id || launcher == null ||
                        launcher.orEmpty().any { requiresCoordinatedUpdate(it, selected) }) return@MotionTextButton
                    busy = true
                    scope.launch {
                        try {
                            repository.transient(session, PodmanRequest.apply(runtime, id))
                            onMessage("The server accepted the update. Track it under Update activity.")
                        } catch (failure: Exception) {
                            onMessage(podmanError(failure))
                        } finally {
                            busy = false
                            confirming = null
                            refresh++
                        }
                    }
                }) { Text(if (busy) "Submitting…" else "Update") }
            },
            dismissButton = { MotionTextButton({ confirming = null }, enabled = !busy) { Text("Cancel") } },
        )
    }
}

@Composable
private fun UpdateCard(item: JSONObject, onDetails: () -> Unit, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().shadedSurface().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val name = item.string("name") ?: "Container"
        if (name.equals("Immich", ignoreCase = true)) ApplicationIcon("immich", name, size = 28.dp)
        else Icon(painterResource(R.drawable.ic_apps_container), null, Modifier.size(24.dp))
        MotionTextButton(onDetails, modifier = Modifier.weight(1f)) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(name, style = MaterialTheme.typography.titleSmall)
                item.string("installed_version")?.let { Text("Installed $it", style = MaterialTheme.typography.bodySmall) }
                val available = item.string("available_version")?.let { "Available $it" } ?:
                    if (item.string("state") == "available") "New image available" else updateStateLabel(item.string("state"))
                Text(available, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        action()
    }
}

@Composable
private fun UpdateTechnicalDetails(item: JSONObject) {
    val handler = LocalUriHandler.current
    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item.string("reason")?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        DetailsPanel("Image details", mapOf(
            "Current image" to item.string("image"),
            "Current digest" to (item.string("current_digest") ?: item.string("image_id")),
            "Registry image" to item.string("registry_image"),
            "Registry digest" to (item.string("available_digest") ?: item.string("registry_digest")),
            "Service" to item.string("service"),
            "Expected downtime" to item.string("expected_downtime"),
            "Affected workloads" to item.optJSONArray("affected").strings().joinToString("\n"),
        ))
        item.optJSONArray("images").objects().forEach { image ->
            DetailsPanel(image.string("name") ?: "Image", mapOf(
                "Reference" to image.string("image"),
                "Current digest" to image.string("current_digest"),
                "Available digest" to image.string("available_digest"),
                "Status" to image.string("reason"),
            ))
        }
        val releaseNotes = item.string("release_notes_url")?.let(::verifiedReleaseNotesUrl)
        if (releaseNotes != null) MotionTextButton({ runCatching { handler.openUri(releaseNotes) } }) { Text("Release notes") }
    }
}

private fun verifiedReleaseNotesUrl(value: String): String? = runCatching {
    val uri = URI(value)
    value.takeIf {
        uri.scheme == "https" && uri.rawAuthority == "github.com" &&
            uri.rawPath.matches(Regex("/immich-app/immich/releases(?:/tag/v[0-9]+(?:\\.[0-9]+){1,2})?/?")) &&
            uri.rawFragment == null && uri.rawQuery == null
    }
}.getOrNull()

private fun updatedAtLabel(millis: Long): String = DateTimeFormatter.ofPattern("MMM d, HH:mm")
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

internal fun manualUpdate(item: JSONObject): Boolean = when (item.string("state")) {
    "manual_required" -> true
    "available" -> !item.optBoolean("can_apply")
    else -> false
}

internal fun allAutomaticUpdatesCurrent(eligible: List<JSONObject>, manual: List<JSONObject>): Boolean =
    eligible.all { it.string("state") == "up_to_date" } && manual.isEmpty()

private val runningStates = setOf("queued", "checking", "downloading", "restarting", "downloading_and_restarting", "checking_health", "updating")

private fun updateStateLabel(state: String?): String = when (state) {
    "available" -> "Update available"
    "up_to_date" -> "Up to date"
    "queued" -> "Preparing update"
    "checking" -> "Checking"
    "registry_unavailable" -> "Registry unavailable"
    "manual_required" -> "Manual update required"
    "downloading" -> "Downloading image"
    "restarting" -> "Restarting service"
    "downloading_and_restarting" -> "Downloading image and restarting service"
    "checking_health" -> "Checking container health"
    "updating" -> "Updating"
    "completed" -> "Completed"
    "failed" -> "Update failed"
    else -> "Update status unknown"
}

private fun requiresCoordinatedUpdate(app: LauncherEntry, item: JSONObject): Boolean =
    app.associations.size > 1 && app.associations.any { link ->
        link.context == item.string("context") && when (link.kind) {
            PodmanKind.Containers -> link.id == item.string("id")
            PodmanKind.Services -> link.id == item.string("service")
            else -> false
        }
    }
