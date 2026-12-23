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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.store.AppEmptyState
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.monitoring.stampLabel
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("UNUSED_PARAMETER") // Keep the shared Apps route stable while this page shows managed applications.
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
    var snapshot by remember(discover) { mutableStateOf(discover?.cached()) }
    var release by remember(discover) { mutableStateOf<DiscoverRelease?>(null) }
    var refresh by remember(discover) { mutableIntStateOf(0) }
    var checking by remember(discover) { mutableStateOf(discover != null) }
    var submitting by remember(discover) { mutableStateOf(false) }
    var issue by remember(discover) { mutableStateOf<String?>(null) }
    var notes by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var reviewed by remember { mutableStateOf(false) }

    LaunchedEffect(discover, refresh) {
        val live = discover ?: return@LaunchedEffect
        var requestRefresh = refresh > 0
        var finishedUpdate: String? = null
        while (true) {
            try {
                val report = live.status()
                if (!report.ok || report.state == DiscoverState.Unknown) {
                    issue = report.message.ifBlank { "The app service could not be reached." }
                } else {
                    snapshot = report
                    issue = null
                    val finished = report.takeIf { it.operation == DiscoverActivity.Update && !it.state.installing }?.version
                    if (release == null || requestRefresh || finished != null && finished != finishedUpdate) {
                        release = live.release(requestRefresh)
                        finishedUpdate = finished
                    } else if (!report.state.installing) {
                        release = live.release(false)
                    }
                    requestRefresh = false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                issue = "The app update check could not reach the server."
            } finally {
                checking = false
            }
            delay(if (snapshot?.state?.installing == true || issue != null) 5_000L else 30_000L)
        }
    }
    LaunchedEffect(requestedCheck) {
        val request = requestedCheck ?: return@LaunchedEffect
        val context = request.substringBefore(':')
        val container = request.substringAfter(':', "")
        onCheckConsumed()
        if (validRuntimeContext(context) && PodmanKind.Containers.validId(container)) {
            try {
                repository.transient(session, PodmanRequest.check(context, container))
                onMessage("Podman update check requested. This page shows releases for managed apps.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onMessage(podmanError(failure))
            }
        }
    }

    val current = snapshot
    val candidate = release
    val active = current?.state?.installing == true
    val canUpdate = current?.state in setOf(DiscoverState.Ready, DiscoverState.AccessRequired) &&
        candidate?.state == "available" && issue == null && !submitting && !checking
    val uri = LocalUriHandler.current
    PullToRefreshBox(isRefreshing = checking, onRefresh = {
        if (discover != null && !checking && !submitting) {
            checking = true
            refresh++
        }
    }, modifier = Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                PodmanTitle("App updates")
                candidate?.checkedAt?.let { DiscoverSecondary("Checked ${stampLabel.format(Instant.ofEpochSecond(it))}") }
            }
            when {
                discover == null -> item { AppEmptyState("App updates unavailable", "Set up Discover on the server to check installed apps.", null) }
                issue != null -> item { Text(issue.orEmpty(), color = MaterialTheme.colorScheme.error) }
                checking && candidate == null -> item { DiscoverSecondary("Checking for app updates…") }
            }
            if (active && current != null) item {
                ShadedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${current.lifecycleLabel} ${immich.name}", style = MaterialTheme.typography.titleMedium)
                        if (current.message.isNotBlank()) DiscoverSecondary(current.message)
                        if (issue == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        DiscoverSecondary(if (issue == null) "Continues on your server." else "Showing the last known stage.")
                    }
                }
            }
            if (current?.operation == DiscoverActivity.Update && current.state == DiscoverState.Failed) {
                item { Text(current.message.ifBlank { "The Immich update failed. Review its activity in Discover." },
                    color = MaterialTheme.colorScheme.error) }
            }
            when (candidate?.state) {
                "available", "blocked" -> if (current != null) item {
                    AppReleaseCard(immich, current, candidate, canUpdate, { reviewed = false; confirm = true },
                        { candidate.url?.let { url -> runCatching { uri.openUri(url) }
                            .onFailure { onMessage("No browser is available.") } } }, { notes = true })
                }
                "current" -> if (issue == null && !active && !checking) {
                    item { Text("Your apps are up to date", style = MaterialTheme.typography.titleMedium) }
                }
                "not_installed" -> if (issue == null && !checking) {
                    item { AppEmptyState("No managed apps installed", "Installed Discover apps appear here.", null) }
                }
                "unavailable" -> if (issue == null && !checking) item {
                    Text(candidate.message ?: "Could not check for app updates.", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    if (notes && candidate != null) NexoraDialog(
        onDismissRequest = { notes = false },
        title = { Text("${immich.name} ${candidate.version.orEmpty()} release notes") },
        text = {
            Text(candidate.notes.ifBlank { "Release notes are unavailable." },
                Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()))
        },
        confirmButton = { MotionTextButton({ notes = false }) { Text("Close") } },
    )
    if (confirm && current != null && candidate != null && discover != null) NexoraDialog(
        onDismissRequest = { if (!submitting) confirm = false },
        title = { Text("Update ${immich.name}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The complete app will be offline briefly. A database migration may prevent rolling back to the old version.")
                MotionTextButton({
                    confirm = false
                    notes = true
                }) { Text("Read release notes") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(reviewed, { reviewed = it })
                    Text("I reviewed the release notes and have a current backup of the database and media.")
                }
            }
        },
        confirmButton = {
            MotionTextButton(enabled = reviewed && canUpdate, onClick = {
                confirm = false
                submitting = true
                scope.launch {
                    try {
                        val result = discover.update(current, candidate)
                        if (result.ok && result.state != DiscoverState.Unknown) snapshot = result
                        else onMessage(result.message.ifBlank { "The server did not accept the update." })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        onMessage("Update acceptance is unconfirmed. Checking the original installation.")
                    } finally {
                        submitting = false
                        refresh++
                    }
                }
            }) { Text("Update") }
        },
        dismissButton = { MotionTextButton({ confirm = false }) { Text("Cancel") } },
    )
}

@Composable
private fun AppReleaseCard(listing: DiscoverListing, app: DiscoverSnapshot, release: DiscoverRelease,
    canUpdate: Boolean, onUpdate: () -> Unit, onRelease: () -> Unit, onNotes: () -> Unit) {
    ShadedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DiscoverArtwork(listing)
                Column(Modifier.weight(1f)) {
                    Text(listing.name, style = MaterialTheme.typography.titleMedium)
                    DiscoverSecondary(listOfNotNull(app.version.takeIf(String::isNotBlank), release.version).joinToString(" → "))
                }
                if (release.state == "available") PrimaryButton(onUpdate, enabled = canUpdate) { Text("Update") }
            }
            release.message?.let { DiscoverSecondary(it) }
            if (release.state == "available" && app.state == DiscoverState.Stopped) {
                DiscoverSecondary("Start the app before updating.")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (release.url != null) MotionTextButton(onRelease) { Text("GitHub release") }
                if (release.notes.isNotBlank()) MotionTextButton(onNotes) { Text("Release notes") }
            }
        }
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
