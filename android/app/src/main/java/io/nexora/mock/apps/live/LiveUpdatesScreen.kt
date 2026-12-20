package io.nexora.mock.apps.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.store.AppEmptyState
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.shadedSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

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
    var launcher by remember(serverId, repository) { mutableStateOf(repository.launcher.cached(serverId)) }
    LaunchedEffect(repository, serverId) { launcher = repository.launcher.entries(serverId) }
    val statusLoad = rememberPodmanLoad(repository, session, PodmanRequest.status(), maxAgeMillis = 30_000)
    val status = statusLoad.value?.let { runCatching { PodmanStatus.decode(it) }.getOrNull() }
    val contexts = status?.takeIf(PodmanStatus::installed)?.contexts.orEmpty()
    val requestedContext = requestedCheck?.substringBefore(':')
    val requestedContainer = requestedCheck?.substringAfter(':', missingDelimiterValue = "")
        ?.takeIf(PodmanKind.Containers::validId)
    val context = contexts.firstOrNull { it.id == (requestedContext ?: selectedContext) } ?: contexts.firstOrNull()
    if (context == null) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            PodmanTitle("Updates")
            installedImmich?.let { ImmichReleaseNotice(it, discoverStale) }
            PodmanLoadHint(statusLoad)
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
        if (requestedContext == context.id && requestedContainer != null) {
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
            if (load.value?.string("failure") != null) {
                Text("The last update check did not finish. Check again before applying updates.",
                    color = MaterialTheme.colorScheme.error)
            }
            MotionTextButton({ scope.launch { startCheck() } },
                enabled = !busy && !checking && !runningJob) {
                Text(if (checking) "Checking…" else "Check for updates")
            }
        }
        if (upToDate &&
            load.error == null && load.value?.string("failure") == null && checked && !checking && !runningJob && !busy) {
            item("current") {
                AppEmptyState("You're up to date", "All supported containers in this runtime were checked successfully.", null)
            }
        } else if (!checking && load.value != null && items.isEmpty() && jobs.isEmpty()) item("empty") {
            AppEmptyState("No update results", "Check for updates to see which containers are eligible.", null)
        }
        items(eligible, key = { "eligible:${it.string("id")}" }) { item ->
            val actionable = item.optBoolean("can_apply") && item.string("state") == "available" &&
                launcher != null && item.string("id")?.let(PodmanKind.Containers::validId) == true
            UpdateCard(item) {
                if (actionable) PrimaryButton({ confirming = item },
                    enabled = !busy && !checking && !runningJob && load.error == null && load.value?.string("failure") == null) { Text("Update") }
            }
        }
        installedImmich?.let { snapshot -> item("immich-release") { ImmichReleaseNotice(snapshot, discoverStale) } }
        if (manual.isNotEmpty()) item("manual-header") {
            Text("Manual updates", style = MaterialTheme.typography.titleMedium)
        }
        items(manual, key = { "manual:${it.string("id")}" }) { UpdateCard(it) {} }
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
            }
        }
    }

    val selected = confirming
    if (selected != null) {
        NexoraDialog(
            onDismissRequest = { if (!busy) confirming = null },
            title = { Text("Update ${selected.string("name") ?: "container"}?") },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val affected = selected.optJSONArray("affected").strings()
                    DetailsPanel("Update details", mapOf(
                        "Current image" to selected.string("image"),
                        "Current image ID" to selected.string("image_id"),
                        "Registry image" to (selected.string("registry_image") ?: selected.string("image")),
                        "Registry digest" to selected.string("registry_digest"),
                        "Service" to selected.string("service"),
                        "Expected downtime" to selected.string("expected_downtime"),
                        "Affected workloads" to affected.joinToString("\n"),
                    ))
                    Text("The application can be unavailable while its service restarts. Image rollback does not undo application data changes or database migrations.")
                }
            },
            confirmButton = {
                MotionTextButton(enabled = !busy && load.error == null && !runningJob && !checking, onClick = {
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
private fun UpdateCard(item: JSONObject, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().shadedSurface().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(item.string("name") ?: "Container", style = MaterialTheme.typography.titleSmall)
            Text(updateStateLabel(item.string("state")), style = MaterialTheme.typography.bodyMedium)
            (item.string("reason") ?: item.string("image"))?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        action()
    }
}

internal fun manualUpdate(item: JSONObject): Boolean = when (item.string("state")) {
    "manual_required" -> true
    "available" -> !item.optBoolean("can_apply")
    else -> false
}

internal fun allAutomaticUpdatesCurrent(eligible: List<JSONObject>, manual: List<JSONObject>): Boolean =
    eligible.isNotEmpty() && eligible.all { it.string("state") == "up_to_date" } &&
        manual.none { it.string("state") == "available" }

private val runningStates = setOf("checking", "downloading", "restarting", "downloading_and_restarting", "checking_health", "updating")

private fun updateStateLabel(state: String?): String = when (state) {
    "available" -> "Update available"
    "up_to_date" -> "Up to date"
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
