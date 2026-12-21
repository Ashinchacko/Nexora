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
internal fun LiveUpdatesScreen(
    session: String,
    serverId: String,
    repository: LiveAppsRepository,
    requestedCheck: String?,
    onCheckConsumed: () -> Unit,
    onMessage: (String) -> Unit,
    onUpdateSnapshot: (JSONObject) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var selectedContext by rememberSaveable { mutableStateOf("") }
    var acceptedJobId by rememberSaveable(serverId, session) { mutableStateOf<String?>(null) }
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
    val context = contexts.firstOrNull { it.id == (requestedContext ?: selectedContext) }
        ?: contexts.firstOrNull(PodmanContext::rootless) ?: contexts.firstOrNull()
    if (context == null) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            PodmanTitle("Updates")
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
    val upToDate = items.all { it.string("state") == "up_to_date" }
    val available = items.filter { it.string("state") == "available" }
    val stale = load.value?.optBoolean("stale") == true
    val updatesEnabled = !busy && !checking && !runningJob && acceptedJobId == null &&
        load.error == null && launcher != null
    LaunchedEffect(load.value, load.error, session) {
        if (load.error == null) {
            if (acceptedJobId != null && jobs.any { it.string("id") == acceptedJobId }) acceptedJobId = null
            load.value?.let(onUpdateSnapshot)
        }
    }

    suspend fun startCheck() {
        busy = true
        try {
            repository.transient(session, PodmanRequest.check(context.id))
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
            startCheck()
            onCheckConsumed()
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item("controls") {
            PodmanTitle("Updates")
            if (contexts.size > 1) PodmanContextPicker(contexts, context, { selectedContext = it }, showOwner = false)
            PodmanLoadHint(load, { refresh++ })
            val failure = load.value?.string("failure")
            val updateCount = load.value?.long("available_count") ?: available.size.toLong()
            if (checked || updateCount > 0) Text(
                "$updateCount update${if (updateCount == 1L) "" else "s"} available",
                style = MaterialTheme.typography.titleSmall,
            )
            val lastCheck = load.value?.long("checked_at_ms")?.takeIf { it > 0 }
            lastCheck?.let { Text("Last checked ${updatedAtLabel(it)}", style = MaterialTheme.typography.bodySmall) }
            if (failure != null) Text(updateCheckMessage(failure), color = MaterialTheme.colorScheme.error)
            else if (stale) Text("Some results could be out of date.", style = MaterialTheme.typography.bodySmall)
            if (acceptedJobId != null) Text("Fetching the accepted update’s status.", style = MaterialTheme.typography.bodySmall)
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
        items(available, key = { "available:${it.string("id")}" }) { item ->
            val actionable = freshApplyTarget(item, context.id)
            UpdateCard(item, onDetails = { details = item }) {
                if (actionable) PrimaryButton({ confirming = item },
                    enabled = updatesEnabled) { Text("Update") }
            }
        }
        val failed = items.filter { it.string("state") in setOf("unknown", "registry_unavailable") }
        if (failed.isNotEmpty()) item("check-details") {
            MotionTextButton(onClick = { details = JSONObject().put("name", "Check details")
                .put("images", org.json.JSONArray(failed)) }) { Text("Check details") }
        }
        if (jobs.isNotEmpty()) item("jobs-header") {
            Text("Update activity", style = MaterialTheme.typography.titleMedium)
        }
        items(jobs, key = { "job:${it.string("id")}" }) { job ->
            val workload = job.string("name") ?: job.string("container_name") ?: job.string("container_id")?.take(12)
            Column(Modifier.fillMaxWidth().shadedSurface().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(workload ?: "Container update", style = MaterialTheme.typography.titleSmall)
                Text(updateStateLabel(job.string("state")), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (job.string("state") == "failed" || (job.optJSONArray("logs")?.length() ?: 0) > 0) {
                    val jobDetails = JSONObject().put("name", workload ?: "Container update")
                        .put("reason", job.string("error")?.let(::updateJobMessage))
                        .put("logs", job.optJSONArray("logs"))
                    MotionTextButton(onClick = { details = jobDetails }) { Text("View details") }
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
        val current = available.firstOrNull {
            it.string("id") == selected.string("id") && sameUpdateTarget(selected, it)
        }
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
                MotionTextButton(enabled = updatesEnabled && current?.let { freshApplyTarget(it, context.id) } == true, onClick = {
                    val target = current?.takeIf { freshApplyTarget(it, context.id) } ?: return@MotionTextButton
                    val id = target.string("id") ?: return@MotionTextButton
                    busy = true
                    scope.launch {
                        try {
                            val version = target.string("available_version").takeIf { target.string("service") == "nexora-immich.service" }
                            val receipt = repository.transient(session, PodmanRequest.apply(context.id, id, version))
                            acceptedJobId = receipt.string("id")?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }
                            if (acceptedJobId == null) onMessage("Check Update activity for the server’s response.")
                            else onMessage("The server accepted the update. Track it under Update activity.")
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            onMessage("The update receipt could not be confirmed. Check Update activity before trying again.")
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
        item.optJSONArray("logs").strings().takeLast(8).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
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

internal fun freshApplyTarget(item: JSONObject, context: String, now: Instant = Instant.now()): Boolean {
    val checkedAt = item.string("checked_at")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return false
    return item.string("context") == context && item.string("id")?.let(PodmanKind.Containers::validId) == true &&
        item.string("state") == "available" && item.optBoolean("can_apply") && !item.optBoolean("stale") &&
        !checkedAt.isAfter(now) && checkedAt.isAfter(now.minusSeconds(6 * 60 * 60))
}

private fun sameUpdateTarget(previous: JSONObject, current: JSONObject): Boolean =
    listOf("context", "available_version", "current_digest", "available_digest", "registry_digest", "registry_image")
        .all { previous.string(it) == current.string(it) }

private fun updateCheckMessage(code: String) = when (code) {
    "registry_check_incomplete" -> "Some applications could not be checked. Verified updates remain available."
    "check_timed_out" -> "The registry check timed out."
    else -> "The server could not check for updates."
}

private fun updateJobMessage(code: String) = when (code) {
    "broker_restarted_outcome_unverified", "update_not_verified" ->
        "The server could not verify the update outcome. Review the workload before retrying."
    "conflict", "update_in_progress" -> "The workload changed or another update is running."
    "forbidden" -> "This update is no longer authorized."
    else -> "The server could not complete this update."
}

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
