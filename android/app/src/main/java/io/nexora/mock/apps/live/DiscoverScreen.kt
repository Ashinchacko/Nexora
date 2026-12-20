package io.nexora.mock.apps.live

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.R
import io.nexora.mock.apps.store.AppEmptyState
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.files.live.FilesDataSource
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class DiscoverListing(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val artwork: Int,
)

private val immich = DiscoverListing(
    id = "immich",
    name = "Immich",
    description = "Self-hosted photo and video backup with albums, facial recognition and smart search.",
    category = "Photos & Media",
    artwork = R.drawable.immich_official,
)

private val catalog = listOf(immich)
private fun stageName(stage: String): String = when (stage) {
    "queued" -> "Waiting for the deployment worker"
    "requirements" -> "Checking system requirements"
    "storage" -> "Validating selected storage"
    "release" -> "Downloading and validating the official release configuration"
    "credentials" -> "Generating credentials"
    "directories" -> "Creating application directories"
    "validate" -> "Validating configuration"
    "pull" -> "Downloading container images"
    "start" -> "Starting containers"
    "stop" -> "Stopping containers"
    "restart" -> "Restarting containers"
    "health" -> "Verifying application health"
    "backup" -> "Configuring database backups"
    "autostart" -> "Configuring automatic startup"
    "access" -> "Verifying private HTTPS access"
    "cleanup" -> "Cleaning up temporary files"
    "ready" -> "Completed"
    "failed" -> "Failed"
    else -> stage
}

private val categories = listOf("All") + catalog.map(DiscoverListing::category).distinct()

@Composable
internal fun DiscoverScreen(
    sessionId: String,
    serverId: String,
    repository: LiveAppsRepository,
    discover: DiscoverRepository?,
    files: FilesDataSource?,
    unlockFiles: (() -> Unit)?,
    onPodman: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    var destination by rememberSaveable(serverId) { mutableStateOf("catalog") }
    var direction by remember { mutableIntStateOf(0) }
    var query by rememberSaveable(serverId) { mutableStateOf("") }
    var category by rememberSaveable(serverId) { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var snapshot by remember(discover) { mutableStateOf(discover?.cached()) }
    var issue by remember(discover) { mutableStateOf<String?>(null) }
    var verified by remember(discover) { mutableStateOf(false) }
    var busy by remember(discover) { mutableStateOf(false) }
    var validation by remember(discover) { mutableStateOf<DiscoverSnapshot?>(null) }
    var confirmOperation by remember { mutableStateOf<DiscoverOperation?>(null) }
    var submissionIssue by remember(discover) { mutableStateOf<String?>(null) }

    fun show(route: String, forward: Boolean = true) {
        direction = if (forward) 1 else -1
        destination = route
    }

    LaunchedEffect(discover, lifecycle, refresh) {
        if (discover == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            verified = false
            var failureDelay = 2_500L
            try {
                while (true) {
                    try {
                        val result = discover.status()
                        if (result.state != DiscoverState.Unknown) snapshot = result
                        verified = result.ok && result.state != DiscoverState.Unknown
                        issue = if (verified) null else result.message.ifBlank { "Application deployment is unavailable." }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        verified = false
                        issue = (failure as? IOException)?.message?.take(300)
                            ?: "Could not reach the deployment worker over verified SSH."
                    }
                    failureDelay = if (verified) 2_500L else (failureDelay * 2).coerceAtMost(30_000L)
                    delay(when {
                        !verified -> failureDelay
                        snapshot?.state?.installing == true -> 5_000L
                        else -> 30_000L
                    })
                }
            } finally {
                verified = false
            }
        }
    }

    fun open() {
        val active = discover ?: return
        if (!verified || busy || snapshot?.url == null) return

        busy = true
        scope.launch {
            try {
                val result = active.status()
                if (result.state != DiscoverState.Unknown) snapshot = result
                val url = result.url
                if (url == null) {
                    onMessage("Verified HTTPS access is not available.")
                    return@launch
                }
                if (lifecycle.currentState >= Lifecycle.State.STARTED) {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                    }.onFailure { onMessage("No browser is available.") }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                verified = false
                issue = "Could not verify private application access over SSH."
                refresh++
            } finally {
                busy = false
            }
        }
    }

    fun install(setup: ImmichSetup) {
        val active = discover ?: return
        if (!verified || busy || snapshot?.state != DiscoverState.Idle) return
        busy = true
        validation = null
        submissionIssue = null
        scope.launch {
            try {
                val check = active.preflight(setup)
                if (!check.ok || check.checks.any { it.required && !it.ok }) {
                    validation = check
                    return@launch
                }
                if (!verified || lifecycle.currentState < Lifecycle.State.STARTED) return@launch
                val result = active.install(setup)
                if (result.ok && result.state != DiscoverState.Unknown && result.state != DiscoverState.Idle) {
                    snapshot = result
                    show("progress")
                } else {
                    submissionIssue = result.message.ifBlank { "The server did not accept the installation." }
                    refresh++
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                submissionIssue = "The request could not be confirmed. Checking whether the server started a job."
                verified = false
                refresh++
            } finally {
                busy = false
            }
        }
    }

    fun recheckOrRetry() {
        val active = discover ?: return
        val current = snapshot ?: return
        if (busy) return
        if (!verified || current.state != DiscoverState.Failed || current.jobId.isBlank()) {
            refresh++
            return
        }

        busy = true
        submissionIssue = null
        scope.launch {
            try {
                val result = active.retry(current.jobId)
                if (result.ok && result.state != DiscoverState.Unknown) snapshot = result
                else submissionIssue = result.message.ifBlank { "The server could not retry this installation." }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                verified = false
                submissionIssue = "Could not confirm the retry. Checking the existing job."
            } finally {
                busy = false
                refresh++
            }
        }
    }

    fun manage(operation: DiscoverOperation) {
        val active = discover ?: return
        val current = snapshot ?: return
        if (!verified || busy || !operation.applicable(current.state) || current.jobId.isBlank()) return
        busy = true
        submissionIssue = null
        scope.launch {
            try {
                val result = active.operate(operation, current)
                if (result.ok && result.state != DiscoverState.Unknown) snapshot = result
                else submissionIssue = result.message.ifBlank { "The server did not accept the request." }
                show("progress")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                show("progress")
                verified = false
                submissionIssue = "Could not confirm the request. Checking the existing deployment."
            } finally {
                busy = false
                refresh++
            }
        }
    }

    fun back() = show(if (destination == "setup") "details" else "catalog", forward = false)

    BackHandler(destination != "catalog") { back() }
    val statusHint = when {
        discover == null -> "Configure verified SSH access to install apps."
        issue != null && snapshot != null -> "Showing last known status · reconnecting"
        issue != null -> issue
        !verified && snapshot != null -> "Checking last known status…"
        !verified -> "Checking server status…"
        else -> null
    }
    confirmOperation?.let { operation ->
        NexoraDialog(
            onDismissRequest = { confirmOperation = null },
            title = { Text("${operation.label} Immich?") },
            text = { Text("This applies to the entire Immich deployment.") },
            confirmButton = {
                MotionTextButton({
                    confirmOperation = null
                    manage(operation)
                }, enabled = verified && !busy) { Text(operation.label) }
            },
            dismissButton = { MotionTextButton({ confirmOperation = null }) { Text("Cancel") } },
        )
    }
    val actionLabel = when (snapshot?.state) {
        DiscoverState.Idle -> "Install"
        DiscoverState.Queued, DiscoverState.Running -> "Progress"
        DiscoverState.Ready -> if (snapshot?.url != null) "Open" else "Details"
        else -> "Details"
    }
    val action = {
        when (actionLabel) {
            "Open" -> open()
            "Progress" -> show("progress")
            "Install" -> {
                validation = null
                submissionIssue = null
                show("setup")
            }
            else -> show("details")
        }
    }

    MotionDestination(destination, direction, Modifier.fillMaxSize()) {
        when (destination) {
            "launchers" -> Column(Modifier.fillMaxSize()) {
                MotionTextButton(::back, Modifier.padding(horizontal = 8.dp)) { Text("Back to Discover") }
                LauncherScreen(sessionId, serverId, repository, onMessage)
            }
            "setup" -> {
                val current = snapshot
                if (current?.state == DiscoverState.Idle) {
                    ImmichSetupScreen(current, verified, busy, validation, submissionIssue, statusHint,
                        files, unlockFiles, ::back, ::install)
                } else {
                    DiscoverProgress(current, verified, busy, statusHint, submissionIssue, ::back,
                        ::recheckOrRetry, ::open, onPodman)
                }
            }
            "progress" -> DiscoverProgress(snapshot, verified, busy, statusHint, submissionIssue, ::back,
                ::recheckOrRetry, ::open, onPodman)
            "details" -> DiscoverPage("Immich", ::back) {
                DiscoverArtwork(immich)
                Text(immich.description, style = MaterialTheme.typography.bodyLarge)
                DiscoverSecondary(immich.category)
                snapshot?.let {
                    DiscoverSecondary(it.state.label + if (it.manualUpdate) " · Manual update required" else "")
                    if (it.version.isNotBlank()) DiscoverSecondary("Release ${it.version}")
                    if (it.message.isNotBlank()) DiscoverSecondary(it.message)
                    if (it.backupMessage.isNotBlank()) {
                        val backupTime = it.backupAt?.let(::discoverTime)
                        DiscoverSecondary(listOfNotNull(backupTime, it.backupMessage).joinToString(" · "))
                    }
                }
                statusHint?.let { DiscoverSecondary(it) }
                if (snapshot?.state == DiscoverState.Ready && snapshot?.url != null && verified) {
                    Text("Immich is ready", style = MaterialTheme.typography.titleMedium)
                    Text("Open Immich to create its first administrator account. Use the same address in the official Immich app.")
                    VerifiedAccess(snapshot?.url, ::open, onMessage)
                } else if (snapshot?.state == DiscoverState.Idle) {
                    PrimaryButton(action, enabled = verified) { Text("Install") }
                } else if (snapshot?.state?.installing == true ||
                    snapshot?.state in setOf(DiscoverState.Failed, DiscoverState.AccessRequired)
                ) {
                    PrimaryButton({ show("progress") }) { Text("View installation") }
                }
                if (snapshot?.state in setOf(DiscoverState.Ready, DiscoverState.Stopped, DiscoverState.AccessRequired)) {
                    MotionTextButton(onPodman) { Text("View in Podman") }
                    val current = snapshot
                    if (current != null && verified && current.jobId.isNotBlank()) {
                        DiscoverOperation.entries.filter { it.applicable(current.state) }.forEach { operation ->
                            val run = { if (operation == DiscoverOperation.Start) manage(operation) else confirmOperation = operation }
                            MotionOutlinedButton(run, enabled = !busy) { Text("${operation.label} Immich") }
                        }
                    }
                }
                if (!verified) MotionTextButton({ refresh++ }) { Text("Check status") }
            }
            else -> Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoraSearchBar(query, { query = it.take(100) })
                NexoraSegments(categories, category, { category = it }, Modifier.fillMaxWidth())
                statusHint?.let { DiscoverSecondary(it) }
                val results = catalog.filter { entry ->
                    (category == 0 || entry.category == categories.getOrNull(category)) &&
                        listOf(entry.name, entry.description, entry.category).any { it.contains(query.trim(), ignoreCase = true) }
                }
                if (results.isEmpty()) AppEmptyState("No apps found", "Try another search or category.", null)
                results.forEach { listing ->
                    DiscoverCard(listing, snapshot, actionLabel,
                        canAct = actionLabel != "Open" || (verified && !busy),
                        details = { show("details") }, action = action)
                }
                if (issue != null && discover != null) MotionTextButton({ refresh++ }) { Text("Check status") }
                MotionTextButton({ show("launchers") }) { Text("Registered links") }
            }
        }
    }
}

@Composable
private fun DiscoverCard(
    listing: DiscoverListing,
    snapshot: DiscoverSnapshot?,
    actionLabel: String,
    canAct: Boolean,
    details: () -> Unit,
    action: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().shadedSurface().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.weight(1f).clickable(onClickLabel = "View ${listing.name} details", onClick = details),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DiscoverArtwork(listing)
                Column(Modifier.weight(1f)) {
                    Text(listing.name, style = MaterialTheme.typography.titleMedium)
                    DiscoverSecondary(listing.category)
                }
            }
            MotionOutlinedButton(action, enabled = canAct) { Text(actionLabel) }
        }
        Text(listing.description, style = MaterialTheme.typography.bodyMedium)
        DiscoverSecondary(snapshot?.let {
            if (it.manualUpdate) "Update available · Manual update required" else it.state.label
        } ?: "Status unavailable")
    }
}

@Composable
private fun DiscoverArtwork(listing: DiscoverListing) {
    Box(Modifier.size(48.dp).shadedSurface(), contentAlignment = Alignment.Center) {
        Image(painterResource(listing.artwork), contentDescription = null, modifier = Modifier.size(32.dp))
    }
}

@Composable
internal fun DiscoverPage(title: String, back: () -> Unit, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MotionTextButton(back) { Text("Back") }
        Text(title, style = MaterialTheme.typography.headlineSmall)
        content()
    }
}

@Composable
internal fun DiscoverSecondary(value: String) {
    Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun DiscoverProgress(
    snapshot: DiscoverSnapshot?,
    verified: Boolean,
    busy: Boolean,
    statusHint: String?,
    issue: String?,
    back: () -> Unit,
    recheckOrRetry: () -> Unit,
    open: () -> Unit,
    onPodman: () -> Unit,
) {
    var logExpanded by rememberSaveable { mutableStateOf(false) }
    val state = snapshot?.state
    val active = state?.installing == true
    DiscoverPage("Immich installation", back) {
        statusHint?.let { DiscoverSecondary(it) }
        Text(when (state) {
            DiscoverState.Ready -> if (verified && snapshot.url != null) "Immich is ready" else "Installed"
            DiscoverState.AccessRequired -> "Secure access requires configuration"
            else -> state?.label ?: "Checking status"
        }, style = MaterialTheme.typography.titleMedium)
        if (verified && (active || busy)) LinearProgressIndicator(Modifier.fillMaxWidth())
        snapshot?.stage?.takeIf { it.isNotBlank() }?.let { Text(stageName(it), style = MaterialTheme.typography.bodyMedium) }
        snapshot?.message?.takeIf { it.isNotBlank() }?.let { DiscoverSecondary(it) }
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (active) DiscoverSecondary("Installation continues on the server when you leave this screen.")
        if (snapshot != null && (snapshot.log.isNotEmpty() || snapshot.stage.isNotBlank())) {
            MotionTextButton({ logExpanded = !logExpanded }) {
                Text(if (logExpanded) "Hide installation log" else "Show installation log")
            }
            if (logExpanded) {
                Column(Modifier.fillMaxWidth().shadedSurface().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    snapshot.log.ifEmpty { listOf(DiscoverLog(snapshot.stage, "", null)) }.forEach { entry ->
                        val label = stageName(entry.stage)
                        val line = listOfNotNull(entry.updatedAt?.let(::discoverTime), label, entry.message)
                            .filter { it.isNotBlank() }.distinct().joinToString(" · ")
                        DiscoverSecondary(line)
                    }
                }
            }
        }
        if (state == DiscoverState.Ready && verified && snapshot.url != null) {
            VerifiedAccess(snapshot.url, open)
            DiscoverSecondary("Use Immich’s first-run page to create its administrator account.")
        }
        if (state in setOf(DiscoverState.Ready, DiscoverState.Stopped, DiscoverState.AccessRequired)) {
            MotionTextButton(onPodman) { Text("View in Podman") }
        }
        if (!verified || state in setOf(DiscoverState.Failed, DiscoverState.AccessRequired, DiscoverState.Stopped)) {
            MotionOutlinedButton(recheckOrRetry, enabled = !busy) {
                Text(if (verified && state == DiscoverState.Failed && snapshot.jobId.isNotBlank()) "Retry installation" else "Check status")
            }
        }
    }
}

private fun discoverTime(epochSeconds: Long): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochSecond(epochSeconds))

@Composable
private fun VerifiedAccess(url: String?, open: () -> Unit, onMessage: (String) -> Unit = {}) {
    if (url == null) return
    val context = LocalContext.current
    DiscoverSecondary(url)
    PrimaryButton(open) { Text("Open Immich") }
    MotionTextButton({
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("Immich address", url))
        onMessage(if (clipboard == null) "Clipboard unavailable." else "Immich address copied.")
    }) { Text("Copy address") }
}
