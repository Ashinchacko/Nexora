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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.R
import io.nexora.mock.apps.store.AppDescription
import io.nexora.mock.apps.store.AppEmptyState
import io.nexora.mock.apps.store.immichDescription
import io.nexora.mock.backup.BackupAdministratorDialog
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.NexoraRefreshBox
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class DiscoverListing(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val artwork: Int,
    val summary: String,
    val features: List<String>,
    val repository: String,
)

internal val immich = DiscoverListing(
    id = "immich",
    name = "Immich",
    description = "Give your photos and videos a home of their own. Immich can back up memories from your phone automatically and make your library available from your personal server.",
    category = "Photos & Media",
    artwork = R.drawable.immich_official,
    summary = "Photo and video backup",
    features = listOf("Automatic photo and video backup", "Albums and timeline browsing", "Facial recognition",
        "Smart photo search", "Access your library across devices", "Keep control of your personal media"),
    repository = "https://github.com/immich-app/immich",
)

private val catalog = listOf(immich)
private fun stageName(stage: String): String = when (stage) {
    "queued" -> "Waiting for the deployment worker"
    "requirements" -> "Checking system requirements"
    "storage", "directories" -> "Preparing storage"
    "release" -> "Downloading configuration"
    "credentials", "validate" -> "Configuring application"
    "pull" -> "Downloading images"
    "start" -> "Starting services"
    "stop" -> "Stopping containers"
    "restart" -> "Restarting containers"
    "health" -> "Checking application health"
    "backup" -> "Configuring database backups"
    "autostart" -> "Configuring automatic startup"
    "access" -> "Verifying private HTTPS access"
    "cleanup" -> "Cleaning up temporary files"
    "ready" -> "Application verified"
    "delete" -> "Removing the app containers"
    "purge" -> "Deleting dedicated app data"
    "verify_release" -> "Verifying release files and downloading images"
    "deleted" -> "Application removed"
    "cancel", "cancelling" -> "Cancelling installation"
    "cancelled" -> "Installation cancelled"
    "cleanup_failed" -> "Cleanup needs attention"
    "failed" -> "Failed"
    else -> stage
}

internal fun installStageLabel(stage: String): String? = when (stage) {
    "queued", "requirements", "storage", "directories", "permissions" -> "Preparing storage"
    "release", "pull" -> "Downloading app"
    "credentials", "validate" -> "Configuring app"
    "start", "health", "autostart", "access", "cleanup" -> "Starting services"
    "ready" -> "Ready"
    else -> null
}

@Composable
internal fun DiscoverScreen(
    sessionId: String,
    serverId: String,
    repository: LiveAppsRepository,
    discover: DiscoverRepository?,
    onPodman: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    var destination by rememberSaveable(serverId) { mutableStateOf("catalog") }
    var direction by remember { mutableIntStateOf(0) }
    var query by rememberSaveable(serverId) { mutableStateOf("") }
    var refresh by remember(discover) { mutableIntStateOf(0) }
    var refreshing by remember(discover) { mutableStateOf(false) }
    var readingStatus by remember(discover) { mutableStateOf(false) }
    var snapshot by remember(discover) { mutableStateOf(discover?.cached()) }
    var issue by remember(discover) { mutableStateOf<String?>(null) }
    var verified by remember(discover) { mutableStateOf(false) }
    var busy by remember(discover) { mutableStateOf(false) }
    var validation by remember(discover) { mutableStateOf<DiscoverSnapshot?>(null) }
    var confirmOperation by remember { mutableStateOf<DiscoverOperation?>(null) }
    var submissionIssue by remember(discover) { mutableStateOf<String?>(null) }
    var confirmCancel by remember(discover) { mutableStateOf<DiscoverSnapshot?>(null) }
    var awaitingCancellation by remember(discover) { mutableStateOf(discover?.pendingCancellation()) }
    var storagePassword by remember(discover) { mutableStateOf<Channel<CharArray?>?>(null) }

    fun show(route: String, forward: Boolean = true) {
        direction = if (forward) 1 else -1
        destination = route
    }

    fun refreshStatus() {
        if (discover == null || busy || refreshing) return
        refreshing = true
        if (!readingStatus) refresh++
    }

    LaunchedEffect(discover, lifecycle, refresh) {
        if (discover == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!refreshing) verified = false
            var failureDelay = 2_500L
            try {
                while (true) {
                    readingStatus = true
                    try {
                        val result = discover.status()
                        verified = result.ok && result.state != DiscoverState.Unknown
                        if (verified) snapshot = result
                        if (verified && awaitingCancellation != null && discover.pendingCancellation() == null) {
                            val confirmed = result.jobId == awaitingCancellation && result.state in setOf(
                                DiscoverState.Cancelling, DiscoverState.Cancelled, DiscoverState.CleanupFailed)
                            submissionIssue = if (confirmed) null
                                else "The server did not confirm cancellation. Review the current status before retrying."
                            awaitingCancellation = null
                        }
                        issue = if (verified) null else result.message.ifBlank { "Application deployment is unavailable." }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        verified = false
                        issue = (failure as? IOException)?.message?.take(300)
                            ?: "Could not reach the deployment worker over verified SSH."
                    } finally {
                        readingStatus = false
                        refreshing = false
                    }
                    failureDelay = if (verified) 2_500L else (failureDelay * 2).coerceAtMost(30_000L)
                    delay(when {
                        !verified -> failureDelay
                        snapshot?.state?.installing == true || awaitingCancellation != null -> 5_000L
                        else -> 30_000L
                    })
                }
            } finally {
                if (lifecycle.currentState < Lifecycle.State.STARTED) {
                    verified = false
                    refreshing = false
                }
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
        if (!verified || busy || snapshot?.state?.installable != true) return
        busy = true
        validation = null
        submissionIssue = null
        scope.launch {
            try {
                if (snapshot?.mounts?.any { it.id == setup.drive && it.needsStorageAccess } == true) {
                    active.prepareStorage(setup) {
                        withContext(Dispatchers.Main.immediate) {
                            val password = Channel<CharArray?>(1, onUndeliveredElement = { it?.fill('\u0000') })
                            storagePassword = password
                            try {
                                password.receive()
                            } finally {
                                storagePassword = null
                                password.cancel()
                            }
                        }
                    }
                    val current = active.status()
                    snapshot = current
                    if (!current.ok || current.mounts.none {
                            it.id == setup.drive && !it.needsStorageAccess && it.installPath != null
                        }) {
                        submissionIssue = "This drive is still unavailable. Check that it is mounted and retry."
                        return@launch
                    }
                }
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
            } catch (failure: Exception) {
                submissionIssue = if (snapshot?.mounts?.any { it.id == setup.drive && it.needsStorageAccess } == true)
                    (failure as? IOException)?.message?.take(300) ?: "Storage could not be prepared. Recheck this drive."
                    else "The request could not be confirmed. Checking whether the server started a job."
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
            refreshStatus()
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

    fun manage(operation: DiscoverOperation, confirmation: String? = null) {
        val active = discover ?: return
        val current = snapshot ?: return
        if (!verified || busy || !operation.applicable(current) || current.jobId.isBlank()) return
        busy = true
        submissionIssue = null
        scope.launch {
            try {
                val result = active.operate(operation, current, confirmation)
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

    fun cancelInstallation(expected: DiscoverSnapshot) {
        val active = discover ?: return
        val current = snapshot ?: return
        if (!verified || busy || !current.canCancel || current.jobId != expected.jobId ||
            awaitingCancellation != null) return

        busy = true
        submissionIssue = null
        show("progress")
        scope.launch {
            try {
                val result = active.cancel(current)
                if (result.ok) snapshot = result
                else {
                    val message = result.message
                    submissionIssue = if (message == "Unknown action or deployment.")
                        "Run Nexora Update or Repair on the server to enable installation cancellation."
                    else message.ifBlank { "The server did not accept cancellation." }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                awaitingCancellation = active.pendingCancellation()
                verified = false
                submissionIssue = "Could not confirm cancellation. Checking the existing job."
            } finally {
                busy = false
                refresh++
            }
        }
    }

    fun installAgain() {
        validation = null
        submissionIssue = null
        show("setup")
    }

    fun back() = show(if (destination in setOf("setup", "progress")) "details" else "catalog", forward = false)

    BackHandler(destination != "catalog") { back() }
    val statusHint = when {
        discover == null -> "Configure verified SSH access to install apps."
        issue != null && snapshot != null -> "Showing last known status · reconnecting"
        issue != null -> issue
        !verified && snapshot != null -> "Checking last known status…"
        !verified -> "Checking server status…"
        else -> null
    }
    storagePassword?.let { password ->
        BackupAdministratorDialog(discover?.storageAccount, { answer ->
            if (!password.trySend(answer).isSuccess) answer?.fill('\u0000')
        }, purpose = "Immich storage setup")
    }
    confirmCancel?.let { current ->
        val retry = current.state == DiscoverState.CleanupFailed
        NexoraDialog(
            onDismissRequest = { confirmCancel = null },
            title = { Text(if (retry) "Retry cleanup?" else "Cancel installation?") },
            text = {
                Text(if (retry) "Nexora will retry removing the remaining installation resources."
                    else "All files and resources created during this installation will be removed.")
            },
            confirmButton = {
                MotionTextButton(onClick = {
                    confirmCancel = null
                    cancelInstallation(current)
                }, enabled = verified && !busy && awaitingCancellation == null) {
                    Text(if (retry) "Retry cleanup" else "Cancel installation")
                }
            },
            dismissButton = { MotionTextButton({ confirmCancel = null }) { Text(if (current.state.installing) "Keep installing" else "Back") } },
        )
    }
    confirmOperation?.let { operation ->
        var confirmation by remember(operation) { mutableStateOf("") }
        NexoraDialog(
            onDismissRequest = { confirmOperation = null },
            title = { Text(if (operation == DiscoverOperation.Purge) "Permanently delete Immich?"
                else if (operation == DiscoverOperation.Delete) "Remove Immich?" else "${operation.label} Immich?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(when (operation) {
                        DiscoverOperation.Delete -> "This removes the managed containers and disables automatic startup. Your photos, database and settings stay available for restoration."
                        DiscoverOperation.Purge -> "This permanently deletes the verified Immich media, database and settings. Type DELETE IMMICH to continue."
                        else -> "This applies to the entire Immich deployment."
                    })
                    if (operation == DiscoverOperation.Purge) {
                        OutlinedTextField(confirmation, { confirmation = it.take(20) }, singleLine = true,
                            label = { Text("DELETE IMMICH") })
                    }
                }
            },
            confirmButton = {
                MotionTextButton({
                    confirmOperation = null
                    manage(operation, confirmation)
                }, enabled = verified && !busy &&
                    (operation != DiscoverOperation.Purge || confirmation == "DELETE IMMICH")) { Text(operation.label) }
            },
            dismissButton = { MotionTextButton({ confirmOperation = null }) { Text("Cancel") } },
        )
    }
    MotionDestination(destination, direction, Modifier.fillMaxSize()) {
        when (destination) {
            "launchers" -> Column(Modifier.fillMaxSize()) {
                MotionTextButton(::back, Modifier.padding(horizontal = 8.dp)) { Text("Back to Discover") }
                LauncherScreen(sessionId, serverId, repository, onMessage)
            }
            "setup" -> {
                val current = snapshot
                if (current != null && current.state.installable) {
                    ImmichSetupScreen(current, verified, busy, validation, submissionIssue, statusHint,
                        checkDrive = { setup ->
                            validation = null
                            requireNotNull(discover).preflight(setup)
                        }, back = ::back, install = ::install)
                } else {
                    DiscoverProgress(current, verified, busy, statusHint, submissionIssue, ::back,
                        ::recheckOrRetry, ::open, onPodman, awaitingCancellation != null, { confirmCancel = it }, ::installAgain, refreshing, ::refreshStatus)
                }
            }
            "progress" -> DiscoverProgress(snapshot, verified, busy, statusHint, submissionIssue, ::back,
                ::recheckOrRetry, ::open, onPodman, awaitingCancellation != null, { confirmCancel = it }, ::installAgain, refreshing, ::refreshStatus)
            "details" -> DiscoverPage("Discover", ::back, refreshing, ::refreshStatus, discover != null && !busy) {
                val current = snapshot
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DiscoverArtwork(immich, large = true)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(immich.name, style = MaterialTheme.typography.titleLarge)
                        DiscoverSecondary(immich.category)
                        DiscoverSecondary(listOfNotNull(current?.version?.takeIf(String::isNotBlank),
                            current?.lifecycleLabel ?: "Status unavailable").joinToString(" · "))
                    }
                }
                statusHint?.let { DiscoverSecondary(it) }
                current?.startBlocked?.let { DiscoverSecondary(it) }
                if (current?.state == DiscoverState.Ready && verified && current.url != null) {
                    VerifiedAccess(current.url, ::open, onMessage)
                } else if (current?.state == DiscoverState.Deleted) {
                    PrimaryButton({ manage(DiscoverOperation.Start) }, Modifier.fillMaxWidth(),
                        enabled = verified && !busy && DiscoverOperation.Start.applicable(current)) { Text("Restore app") }
                    DiscoverSecondary("Your data is preserved.")
                } else if (current?.state?.installable == true) {
                    PrimaryButton(onClick = ::installAgain, enabled = verified && awaitingCancellation == null) { Text("Install") }
                } else if (current?.state?.installing == true ||
                    current?.state in setOf(DiscoverState.Failed, DiscoverState.AccessRequired, DiscoverState.CleanupFailed)
                ) {
                    PrimaryButton({ show("progress") }) { Text("View status") }
                    if (current?.canCancel == true) {
                        MotionOutlinedButton({ confirmCancel = current }, Modifier.fillMaxWidth(),
                            enabled = verified && !busy && awaitingCancellation == null) {
                            Text(if (current.state == DiscoverState.CleanupFailed) "Retry cleanup" else "Cancel installation")
                        }
                    }
                }

                AppDescription(immichDescription, immich.description, immich.features)

                val operations = current?.takeIf { it.jobId.isNotBlank() }?.let { installed ->
                    listOf(DiscoverOperation.Restart, DiscoverOperation.Stop, DiscoverOperation.Start,
                        DiscoverOperation.Delete, DiscoverOperation.Purge).filter { operation ->
                        operation.applicable(installed) &&
                            (operation != DiscoverOperation.Start || installed.state == DiscoverState.Stopped)
                    }
                }.orEmpty()
                if (operations.isNotEmpty()) {
                    ShadedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(horizontal = 12.dp).padding(top = 10.dp)) {
                            Text("Manage app", style = MaterialTheme.typography.titleMedium)
                            operations.forEachIndexed { index, operation ->
                                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                DiscoverManageRow(operation.label, verified && !busy,
                                    destructive = operation == DiscoverOperation.Purge) {
                                    if (operation == DiscoverOperation.Start) manage(operation) else confirmOperation = operation
                                }
                            }
                        }
                    }
                }
                if (issue != null && discover != null) MotionTextButton(::refreshStatus) { Text("Retry") }
            }
            else -> NexoraRefreshBox(refreshing, ::refreshStatus, Modifier.fillMaxSize(), enabled = discover != null && !busy) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NexoraSearchBar(query, { query = it.take(100) }, prompt = "Discover apps")
                    statusHint?.let { DiscoverSecondary(it) }
                    val results = catalog.filter { entry ->
                        listOf(entry.name, entry.summary, entry.description, entry.category).any { it.contains(query.trim(), ignoreCase = true) }
                    }
                    if (results.isEmpty()) AppEmptyState("No apps found", "Try another search.", null)
                    results.groupBy(DiscoverListing::category).forEach { (category, listings) ->
                        Text(category, style = MaterialTheme.typography.titleMedium)
                        listings.forEach { listing -> DiscoverCard(listing, snapshot) { show("details") } }
                    }
                    if (issue != null && discover != null) MotionTextButton(::refreshStatus) { Text("Retry") }
                    MotionTextButton({ show("launchers") }) { Text("Registered links") }
                }
            }
        }
    }
}

@Composable
private fun DiscoverCard(listing: DiscoverListing, snapshot: DiscoverSnapshot?, details: () -> Unit) {
    ShadedCard(details, Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            DiscoverArtwork(listing)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(listing.name, style = MaterialTheme.typography.titleMedium)
                Text(listing.summary, style = MaterialTheme.typography.bodySmall)
                DiscoverSecondary(when (snapshot?.state) {
                    DiscoverState.Ready, DiscoverState.AccessRequired -> "Installed"
                    null -> "Status unavailable"
                    else -> snapshot.lifecycleLabel
                })
            }
            DashIcon(DashGlyph.Arrow, MaterialTheme.colorScheme.onSurface, Modifier.size(18.dp))
        }
    }
}

@Composable
private fun DiscoverManageRow(label: String, enabled: Boolean, destructive: Boolean = false, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val tint = when {
        !enabled -> scheme.onSurface.copy(alpha = .38f)
        destructive -> scheme.error
        else -> scheme.onSurface
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 3.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = tint, style = MaterialTheme.typography.bodyMedium)
        DashIcon(DashGlyph.Arrow, tint, Modifier.size(18.dp))
    }
}

@Composable
internal fun DiscoverArtwork(listing: DiscoverListing, large: Boolean = false) {
    Box(Modifier.size(if (large) 68.dp else 48.dp).shadedSurface(), contentAlignment = Alignment.Center) {
        Image(painterResource(listing.artwork), contentDescription = null, modifier = Modifier.size(if (large) 47.dp else 32.dp))
    }
}

@Composable
internal fun DiscoverPage(
    title: String,
    back: () -> Unit,
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
    refreshEnabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val body: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) { content() }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            MotionIconButton(back, modifier = Modifier.semantics { contentDescription = "Back" }) {
                DashIcon(DashGlyph.Arrow, MaterialTheme.colorScheme.onBackground, Modifier.size(22.dp).rotate(180f))
            }
            Text(title, style = MaterialTheme.typography.headlineSmall)
        }
        if (onRefresh == null) body()
        else NexoraRefreshBox(refreshing, onRefresh, Modifier.weight(1f), enabled = refreshEnabled, content = body)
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
    awaitingCancellation: Boolean,
    onCancel: (DiscoverSnapshot) -> Unit,
    installAgain: () -> Unit,
    refreshing: Boolean,
    refreshStatus: () -> Unit,
) {
    var logExpanded by rememberSaveable { mutableStateOf(false) }
    val state = snapshot?.state
    val active = state?.installing == true
    val install = snapshot?.operation == DiscoverActivity.Install
    val operationTitle = snapshot?.operation?.title
    DiscoverPage(if ((active || state == DiscoverState.Failed) && operationTitle != null &&
        state != DiscoverState.Cancelling) "$operationTitle Immich" else "Immich status", back, refreshing, refreshStatus, !busy) {
        statusHint?.let { DiscoverSecondary(it) }
        Text(if (install && state == DiscoverState.Ready) "Ready" else snapshot?.lifecycleLabel ?: "Checking status",
            style = MaterialTheme.typography.titleMedium)
        if (verified && (active || busy)) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (awaitingCancellation) DiscoverSecondary("Waiting for the server to confirm cancellation.")
        snapshot?.stage?.takeIf { it.isNotBlank() && (active || state == DiscoverState.Failed) &&
            state != DiscoverState.Cancelling }?.let {
            val stage = if (install) installStageLabel(it) else stageName(it)
            stage?.let { label -> Text(label, style = MaterialTheme.typography.bodyMedium) }
        }
        snapshot?.message?.takeIf { it.isNotBlank() && (!active || !install) }?.let { DiscoverSecondary(it) }
        snapshot?.startBlocked?.let { DiscoverSecondary(it) }
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (active) DiscoverSecondary("This operation continues on the server when you leave this screen.")
        if (snapshot?.canCancel == true && state != DiscoverState.Cancelling) {
            MotionOutlinedButton({ onCancel(snapshot) }, Modifier.fillMaxWidth(),
                enabled = verified && !busy && !awaitingCancellation) {
                Text(if (state == DiscoverState.CleanupFailed) "Retry cleanup" else "Cancel installation")
            }
        }
        if (state == DiscoverState.Cancelled) {
            PrimaryButton(installAgain, Modifier.fillMaxWidth(), enabled = verified && !busy) { Text("Install again") }
        }
        if (snapshot != null && (snapshot.log.isNotEmpty() || snapshot.stage.isNotBlank())) {
            MotionTextButton({ logExpanded = !logExpanded }) {
                Text(if (logExpanded) "Hide activity log" else "Show activity log")
            }
            if (logExpanded) {
                Column(Modifier.fillMaxWidth().shadedSurface().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    snapshot.log.ifEmpty { listOf(DiscoverLog(snapshot.stage, snapshot.message, null)) }.forEach { entry ->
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
            MotionTextButton(onPodman) { Text("View containers in Podman") }
        }
        if (verified && state == DiscoverState.Failed && snapshot?.jobId?.isNotBlank() == true) {
            MotionOutlinedButton(recheckOrRetry, enabled = !busy) { Text("Retry operation") }
        } else if (!verified && statusHint != null) {
            MotionOutlinedButton(refreshStatus, enabled = !busy && !refreshing) { Text("Retry connection") }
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
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PrimaryButton(open, Modifier.weight(1f)) { Text("Open web app") }
        MotionOutlinedButton({
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("Immich address", url))
            onMessage(if (clipboard == null) "Clipboard unavailable." else "Immich address copied.")
        }, modifier = Modifier.weight(1f)) { Text("Copy address") }
    }
}
