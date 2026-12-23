package io.nexora.mock

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.auth.admin.AdministrationScreen
import io.nexora.mock.auth.ui.AuthBackdrop
import io.nexora.mock.auth.ui.NexoraWordmark
import io.nexora.mock.auth.ui.PairingScreen
import io.nexora.mock.auth.ui.SignInScreen
import io.nexora.mock.auth.ui.StartupScreen
import io.nexora.mock.design.LocalDashboardMotionReady
import io.nexora.mock.design.LocalNexoraDark
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraTheme
import io.nexora.mock.design.PrimaryButton
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.ViewModelProvider
import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.extras.PowerCommand
import io.nexora.mock.extras.PowerStatus
import io.nexora.mock.extras.powerMessage
import io.nexora.mock.extras.verifiedPowerReturn
import io.nexora.mock.notifications.data.ServerEventTemplates
import io.nexora.mock.notifications.data.ServerEventType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import io.nexora.mock.notifications.data.PersistentNotificationsRepository
import io.nexora.mock.monitoring.stampLabel
import io.nexora.mock.settings.Appearance
import io.nexora.mock.terminal.SshTerminalModel
import io.nexora.mock.files.live.SftpFilesModel
import io.nexora.mock.auth.Pairing
import io.nexora.mock.updates.SystemUpdatesModel
import io.nexora.mock.updates.UpdateConnection
import io.nexora.mock.updates.UpdateJobStatus
import io.nexora.mock.backup.SystemBackupModel
import io.nexora.mock.backup.BackupReconnectScreen
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
internal fun AuthenticatedApp(
    dashboard: DashboardViewModel,
    auth: PairedAuthRepository,
    notifications: PersistentNotificationsRepository,
    development: Boolean,
    playStartup: Boolean,
    links: StateFlow<NexoraLink?>,
    terminal: SshTerminalModel,
    sftp: SftpFilesModel,
    unlockFiles: (String, Pairing) -> Unit,
    onLinkHandled: (NexoraLink) -> Unit,
    updateSystemBars: (dark: Boolean) -> Unit,
) {
    val access by auth.state.collectAsStateWithLifecycle()
    val connection by auth.connection.collectAsStateWithLifecycle()
    val dashboardState by dashboard.state.collectAsStateWithLifecycle()
    val link by links.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val protectedState = rememberSaveableStateHolder()
    var startup by remember { mutableStateOf(playStartup) }
    var changingServer by rememberSaveable { mutableStateOf(false) }
    var confirmForget by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var signInError by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    val paired = connection
    val signedIn = (access as? AuthState.SignedIn)?.takeIf { !changingServer && auth.hasCurrentAccess() }
    val identity = paired?.server
    val activity = LocalActivity.current as ComponentActivity
    val updatesModel = remember(activity) { ViewModelProvider(activity)[SystemUpdatesModel::class.java] }
    val backupModel = remember(activity) { ViewModelProvider(activity)[SystemBackupModel::class.java] }
    val systemUpdates by updatesModel.state.collectAsStateWithLifecycle()
    val systemBackup by backupModel.state.collectAsStateWithLifecycle()
    var hideBackupRecovery by remember(access) { mutableStateOf(false) }
    val recoverySession by produceState<String?>(null, access, changingServer) {
        value = null
        while (access is AuthState.ConnectionLost && !changingServer) {
            value = auth.cachedSessionId()
            if (value == null) break
            delay(1_000)
        }
    }
    var savedSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(access, signedIn?.session?.id) {
        val permitted = signedIn?.session?.id ?: auth.cachedSessionId()
        savedSessionId?.takeIf { it != permitted }?.let(protectedState::removeState)
        savedSessionId = permitted
        if (permitted == null && access !is AuthState.Restoring) {
            updatesModel.clear()
            backupModel.clear()
        }
    }

    val pairedKey = paired?.pairing?.let { "${it.address}#${it.fingerprint}" }
    // Persist the submitted request identity through configuration changes. The
    // authentication repository continues to own the pairing and session.
    var power by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var powerResult by rememberSaveable { mutableStateOf<String?>(null) }
    var requestInFlight by remember { mutableStateOf(false) }
    var observedOffline by rememberSaveable { mutableStateOf(false) }
    val pending = power?.takeIf { it[0] == pairedKey }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val powerTitle = when {
        pending == null -> null
        pending[1] == "shutdown" && access is AuthState.ConnectionLost -> "Server offline"
        pending[1] == "shutdown" -> "Shutting down server"
        else -> "Restarting server"
    }

    fun powerEvent(id: String, type: ServerEventType, message: String) {
        val profile = dashboardState.profile ?: return
        notifications.accept(ServerEventTemplates.create(
            "power:$id:${type.name}", profile.id, identity?.hostname ?: identity?.name ?: "Nexora server",
            type, System.currentTimeMillis(), detail = message,
        ))
    }

    LaunchedEffect(signedIn?.session?.id, paired?.pairing, systemBackup, dashboardState.profile?.id) {
        val session = signedIn?.session?.id ?: return@LaunchedEffect
        val pairing = paired?.pairing ?: return@LaunchedEffect
        val profile = dashboardState.profile ?: return@LaunchedEffect
        if (!backupModel.belongsTo(session, pairing)) return@LaunchedEffect
        fun send(id: String, kind: ServerEventType, at: Long, message: String, ongoing: String? = null) {
            notifications.accept(ServerEventTemplates.create(
                "system-backup:${pairing.fingerprint}:$id", profile.id,
                identity?.hostname ?: identity?.name ?: "Nexora server", kind, at,
                detail = message, ongoingKey = ongoing,
            ))
        }
        systemBackup.backgroundJob?.let { job ->
            val finished = job.finished ?: return@let
            if (job.success) send("background:${job.id}", ServerEventType.BACKUP_COMPLETED, finished,
                job.detail ?: "The server verified the backup.")
            else if (job.status in setOf("failed", "interrupted")) {
                send("background:${job.id}", ServerEventType.BACKUP_FAILED, finished, job.detail ?: job.label)
            }
        }
        if (systemBackup.error != null) return@LaunchedEffect
        val report = systemBackup.report
        val code = report?.alertCode
        val ongoing = "snapshot-protection:${pairing.fingerprint}"
        if (code == null) {
            if (report?.status == "active") notifications.resolveOngoing(profile.id, ongoing)
        } else if (report.alert != null) {
            val type = when (code) {
                "cleanup" -> ServerEventType.BACKUP_CLEANUP_FAILED
                "space" -> ServerEventType.BACKUP_LOW_SPACE
                "disabled" -> ServerEventType.BACKUP_PROTECTION_DISABLED
                else -> ServerEventType.BACKUP_FAILED
            }
            send("$code:${System.currentTimeMillis() / 60_000}", type, System.currentTimeMillis(), report.alert, ongoing)
        }
        report?.ui?.registeredBackups.orEmpty().forEach { job ->
            val run = job.latest ?: return@forEach
            if (run.operationId != null) return@forEach
            val finished = run.finished ?: run.started?.takeIf { run.status == "interrupted" } ?: return@forEach
            if (run.status == "failed" || run.status == "interrupted") {
                val type = if (run.error in setOf("destination_full", "insufficient_space")) {
                    ServerEventType.BACKUP_LOW_SPACE
                } else ServerEventType.BACKUP_FAILED
                send("registered:${job.id}:${run.id}", type, finished,
                    "${job.name}: ${run.detail ?: run.label}")
            } else if (run.status == "succeeded" && run.manual) {
                send("registered:${job.id}:${run.id}", ServerEventType.BACKUP_COMPLETED, finished,
                    "${job.name}: ${run.label}")
            }
        }
        val job = systemBackup.jobs?.job ?: return@LaunchedEffect
        val finished = job.finished ?: return@LaunchedEffect
        if (systemBackup.checked && systemBackup.jobs?.error == null && job.operation == "create") {
            if (job.success) send("${job.id}:completed", ServerEventType.BACKUP_COMPLETED, finished, job.result)
            else if (job.state == "failed") send("${job.id}:failed", ServerEventType.BACKUP_FAILED, finished, job.result)
        }
    }

    LaunchedEffect(signedIn?.session?.id, paired?.pairing, systemUpdates, dashboardState.profile?.id) {
        val sessionId = signedIn?.session?.id ?: return@LaunchedEffect
        val activePairing = paired?.pairing ?: return@LaunchedEffect
        val profile = dashboardState.profile ?: return@LaunchedEffect
        if (!updatesModel.belongsTo(sessionId, activePairing) || systemUpdates.connection != UpdateConnection.Online) {
            return@LaunchedEffect
        }
        fun notify(id: String, type: ServerEventType, timestamp: Long, detail: String) {
            notifications.accept(ServerEventTemplates.create(
                "system-updates:${activePairing.fingerprint}:$id", profile.id,
                identity?.hostname ?: identity?.name ?: "Nexora server", type, timestamp, detail = detail,
            ))
        }
        val snapshot = systemUpdates.snapshot
        val checkedAt = snapshot?.checkedAt
        if (snapshot != null && checkedAt != null && !systemUpdates.checking &&
            systemUpdates.checkError == null && snapshot.packages.isNotEmpty()) {
            val packages = snapshot.packages.map { it.name to it.availableVersion }
            notify("packages:${packages.hashCode()}", ServerEventType.SYSTEM_UPDATES_AVAILABLE, checkedAt.toEpochMilli(),
                "${packages.size} package updates are available.")
            if ((snapshot.securityCount ?: 0) > 0) {
                val security = snapshot.packages.filter { it.security }.map { it.name to it.availableVersion }
                notify("security:${security.hashCode()}", ServerEventType.SECURITY_UPDATES_AVAILABLE, checkedAt.toEpochMilli(),
                    "${snapshot.securityCount} packages have available security fixes.")
            }
        }
        if (systemUpdates.jobError != null) return@LaunchedEffect
        val job = systemUpdates.job ?: return@LaunchedEffect
        when (job.status) {
            UpdateJobStatus.Active -> notify("${job.id}:started", ServerEventType.SYSTEM_UPDATE_STARTED,
                job.startedAt.toEpochMilli(), "A system upgrade is active. Open Updates to view its progress.")
            UpdateJobStatus.Completed -> job.finishedAt?.toEpochMilli()?.let { finished ->
                notify("${job.id}:completed", ServerEventType.SYSTEM_UPDATE_COMPLETED, finished,
                    job.detail ?: "The upgrade completed successfully.")
                if (job.rebootRecommended) notify("${job.id}:restart", ServerEventType.SYSTEM_RESTART_RECOMMENDED,
                    finished, "The running kernel was replaced. Review restart options in Updates.")
            }
            UpdateJobStatus.Failed -> job.finishedAt?.toEpochMilli()?.let { finished ->
                notify("${job.id}:failed", ServerEventType.SYSTEM_UPDATE_FAILED, finished,
                    job.detail ?: "Open Updates to review the recorded result.")
            }
            UpdateJobStatus.Interrupted, UpdateJobStatus.Unknown -> Unit
        }
    }

    fun requestPower(command: PowerCommand, verified: PowerStatus) {
        val session = signedIn ?: return
        val key = pairedKey ?: return
        if (pending != null || requestInFlight || !verified.permits(command)) return
        requestInFlight = true
        observedOffline = false
        powerResult = null
        val cached = dashboard.metrics.cachedReadings(session.session.id).joinToString("\n") {
            "${it.label} · ${it.value} · ${stampLabel.format(it.at)}"
        }
        power = arrayListOf(key, command.wire, verified.ticket, verified.boot, cached, System.currentTimeMillis().toString())
        scope.launch {
            try {
                val reply = auth.requestPower(session.session.id, command.wire, verified.ticket)
                check(reply.optString("id") == verified.ticket && reply.optString("state") == "accepted")
                val type = if (command == PowerCommand.Restart) ServerEventType.SERVER_RESTART_REQUESTED else ServerEventType.SERVER_SHUTDOWN_REQUESTED
                powerEvent(verified.ticket, type, "Nexora accepted the graceful power request.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val failure = error as? ApiFailure
                // A lost response is ambiguous. Never send the power request again.
                if (failure != null && failure.status != 0) {
                    power = null
                    powerResult = powerMessage(failure.code)
                    powerEvent(verified.ticket, ServerEventType.SERVER_POWER_FAILED, requireNotNull(powerResult))
                } else {
                    powerResult = "Acknowledgement unavailable. Nexora is checking the server."
                }
            } finally {
                requestInFlight = false
            }
        }
    }

    LaunchedEffect(pending?.get(2), requestInFlight, lifecycle) {
        val operation = pending ?: return@LaunchedEffect
        if (requestInFlight) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var backoff = 2_000L
            while (power?.get(2) == operation[2]) {
                delay(backoff)
                if (auth.state.value is AuthState.ConnectionLost) observedOffline = true
                val state = auth.refresh()
                if (state is AuthState.ConnectionLost) observedOffline = true
                if (state is AuthState.Unpaired) {
                    power = null
                    break
                }
                if (state is AuthState.SignedIn && auth.hasCurrentAccess()) {
                    val current = try {
                        PowerStatus.decode(auth.powerStatus(state.session.id))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (current != null) {
                        if (verifiedPowerReturn(operation[1], operation[3], current.boot, observedOffline)) {
                            powerResult = if (operation[1] == "reboot") "Server restarted and is back online." else "Server is back online."
                            powerEvent(operation[2], ServerEventType.SERVER_ONLINE, requireNotNull(powerResult))
                            power = null
                        } else if (current.operationId == operation[2] && current.state == "failed") {
                            powerResult = powerMessage(current.reason)
                            powerEvent(operation[2], ServerEventType.SERVER_POWER_FAILED, requireNotNull(powerResult))
                            power = null
                        } else if (System.currentTimeMillis() - operation[5].toLong() > 180_000) {
                            powerResult = "The server is online, but the power operation could not be confirmed."
                            powerEvent(operation[2], ServerEventType.SERVER_POWER_FAILED, requireNotNull(powerResult))
                            power = null
                        }
                    }
                }
                backoff = (backoff * 2).coerceAtMost(30_000)
            }
        }
    }

    fun reconnect() {
        if (busy) return
        auth.beginChecking()
        scope.launch { auth.refresh() }
    }

    fun changeServer() {
        power = null
        powerResult = null
        signInError = null
        changingServer = true
        auth.beginChecking()
    }

    fun endSession(id: String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = auth.signOut(id)
                if (!result.success) actionError = result.message
                signInError = null
            } finally {
                busy = false
            }
        }
    }

    val signIn: @Composable (Boolean) -> Unit = { showBrand ->
        if (paired != null) key(paired.pairing) {
            SignInScreen(
                serverName = identity?.name ?: "Nexora server",
                serverAddress = paired.pairing.address,
                serverPlatform = identity?.platform ?: "Arch Linux",
                initialUsername = "",
                initialRemember = false,
                error = signInError ?: (access as? AuthState.SignedOut)?.reason,
                busy = busy,
                showBrand = showBrand,
                onChangeServer = ::changeServer,
                onForgetServer = { confirmForget = true },
                onSignIn = { username, password, remember ->
                    if (!busy && access is AuthState.SignedOut) {
                        busy = true
                        signInError = null
                        scope.launch {
                            try {
                                val result = auth.signIn(username, password, remember)
                                if (!result.success) signInError = result.message
                            } finally {
                                busy = false
                            }
                        }
                    }
                },
            )
        }
    }

    LaunchedEffect(signedIn?.session?.id) {
        if (signedIn != null && dashboard.state.value.profile == null) dashboard.saveProfile("Nexora server", "")
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        NexoraTheme(if (signedIn == null) Appearance.Mocha else dashboardState.display.theme) {
            val dark = signedIn == null || startup || LocalNexoraDark.current
            SideEffect { updateSystemBars(dark) }
            val surface = when {
                changingServer || access is AuthState.Unpaired -> "connect"
                signedIn != null -> signedIn.session.id
                access is AuthState.SignedOut -> "sign-in"
                else -> "connection-status"
            }
            // Keep the protected shell outside animated exit content so it unmounts as soon as access is lost.
            if (signedIn != null && paired != null && dashboardState.profile != null) {
                MotionDestination(surface, direction = if (startup) 0 else 1,
                    modifier = Modifier.fillMaxSize(), duration = NexoraMotion.Smooth) {
                    protectedState.SaveableStateProvider(signedIn.session.id) {
                        val content = if (startup) Modifier.clearAndSetSemantics {} else Modifier
                        Box(content.fillMaxSize()) {
                            CompositionLocalProvider(LocalDashboardMotionReady provides !startup) {
                                NexoraApp(
                                    dashboard, notifications, development, signedIn, paired,
                                    terminal = terminal,
                                    sftp = sftp,
                                    unlockFiles = { unlockFiles(signedIn.session.id, paired.pairing) },
                                    allowTerminal = { auth.hasCurrentAccess() && auth.cachedSessionId() == signedIn.session.id },
                                    saveSshTarget = { auth.saveSshTarget(signedIn.session.id, it) },
                                    onReconnect = ::reconnect,
                                    onSignOut = { endSession(signedIn.session.id) },
                                    onChangeServer = ::changeServer,
                                    onForgetServer = { confirmForget = true },
                                    powerPending = pending != null,
                                    powerMessage = powerTitle ?: powerResult,
                                    loadPower = { PowerStatus.decode(auth.powerStatus(signedIn.session.id)) },
                                    requestPower = ::requestPower,
                                    incomingLink = link.takeUnless { startup },
                                    onLinkHandled = onLinkHandled,
                                    updatesModel = updatesModel,
                                    updatePackages = { refresh -> auth.systemUpdates(signedIn.session.id, refresh) },
                                    backupModel = backupModel,
                                    fetchBackup = { auth.systemBackup(signedIn.session.id) },
                                    liveAdministration = { modifier ->
                                        AdministrationScreen(signedIn, modifier,
                                            load = { auth.administrators(signedIn.session.id) },
                                            change = { change, password ->
                                                auth.manageAdministrator(signedIn.session.id, change, password)
                                            })
                                    },
                                )
                            }
                        }
                    }
                }
            } else if (!startup) {
                MotionDestination(surface, direction = 1, modifier = Modifier.fillMaxSize(), duration = NexoraMotion.Smooth) {
                    when {
                        changingServer || access is AuthState.Unpaired -> PairingScreen(
                            saved = paired?.pairing,
                            initialError = (access as? AuthState.Unpaired)?.reason,
                            verify = { candidate ->
                                auth.pair(candidate).also {
                                    if (it.success) {
                                        signInError = null
                                        changingServer = false
                                    }
                                }
                            },
                            verifyInvitation = auth::verifyInvitation,
                            enroll = { invitation, password, device, remember ->
                                auth.enroll(invitation, password, device, remember).also {
                                    if (it.success) {
                                        signInError = null
                                        changingServer = false
                                    }
                                }
                            },
                            onBack = if (changingServer && paired != null) ({
                                auth.beginChecking()
                                changingServer = false
                                scope.launch { auth.refresh() }
                            }) else null,
                        )
                        access is AuthState.SignedOut -> signIn(true)
                        access is AuthState.ConnectionLost && !hideBackupRecovery && backupModel.backupVisible &&
                            systemBackup.trackingBackground && recoverySession != null &&
                            paired?.pairing?.let { backupModel.belongsTo(requireNotNull(recoverySession), it) } == true ->
                            BackupReconnectScreen(systemBackup.ui, ::reconnect) { hideBackupRecovery = true }
                        else -> ConnectionRecovery(
                            reason = if (pending != null) {
                                when {
                                    pending[1] == "shutdown" -> "The backend is unreachable. Power-off cannot be verified remotely."
                                    System.currentTimeMillis() - pending[5].toLong() > 180_000 ->
                                        "The server has not returned. Retry or check its console."
                                    else -> "Waiting to verify a new server boot over NetBird."
                                }
                            } else (access as? AuthState.ConnectionLost)?.reason,
                            title = powerTitle,
                            cached = pending?.get(4)?.takeIf { it.isNotBlank() },
                            lastReadings = recoverySession?.takeIf { it == auth.cachedSessionId() }
                                ?.let(dashboard.metrics::cachedReadings).orEmpty(),
                            updateStale = recoverySession?.takeIf { it == auth.cachedSessionId() }?.let { session ->
                                paired?.pairing?.let { updatesModel.belongsTo(session, it) }
                            } == true && systemUpdates.job?.status == UpdateJobStatus.Active,
                            onRetry = ::reconnect,
                            onChangeServer = ::changeServer,
                            onForget = { confirmForget = true },
                        )
                    }
                }
            }
        }
        if (startup) {
            NexoraTheme(Appearance.Mocha) {
                StartupScreen(
                    signedIn = signedIn != null,
                    ready = true,
                    onComplete = { startup = false },
                    signIn = { showBrand -> if (access is AuthState.SignedOut) signIn(showBrand) },
                )
            }
        }
        if (confirmForget && paired != null) {
            NexoraDialog(
                onDismissRequest = { confirmForget = false },
                title = { Text("Forget this server?") },
                text = { Text("Nexora will clear its saved certificate and session. You’ll need the installer’s QR code to pair again.") },
                dismissButton = { MotionTextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
                confirmButton = {
                    MotionTextButton(onClick = {
                        confirmForget = false
                        scope.launch {
                            val result = auth.forget()
                            if (result.success) {
                                changingServer = false
                                signInError = null
                            } else actionError = result.message
                        }
                    }) { Text("Forget server") }
                },
            )
        }
        actionError?.let { error ->
            NexoraDialog(
                onDismissRequest = { actionError = null }, title = { Text("Connection settings") },
                text = { Text(error) },
                confirmButton = { MotionTextButton(onClick = { actionError = null }) { Text("OK") } },
            )
        }
    }
}

@Composable
private fun ConnectionRecovery(
    reason: String?, title: String?, cached: String?, lastReadings: List<OfflineReading>,
    updateStale: Boolean,
    onRetry: () -> Unit, onChangeServer: () -> Unit, onForget: () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        AuthBackdrop(Modifier.matchParentSize())
        Column(Modifier.align(Alignment.Center).widthIn(max = 420.dp).fillMaxWidth().safeDrawingPadding()
            .verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NexoraWordmark(Modifier.size(132.dp, 32.dp))
            Text(title ?: if (reason == null) "Verifying saved connection" else "Connection lost",
                style = MaterialTheme.typography.headlineSmall)
            if (cached != null && lastReadings.isEmpty()) Text("Last readings · Stale\n$cached", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (reason != null) {
                Text(reason, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (updateStale) Text("Last known system update state is stale. Reconnect to verify the original job.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                for (reading in lastReadings) {
                    Text("${reading.label} · ${reading.value} · Stale · ${stampLabel.format(reading.at)}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                PrimaryButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("Retry") }
                MotionTextButton(onClick = onChangeServer) { Text("Change server") }
                MotionTextButton(onClick = onForget) { Text("Forget server") }
            } else {
                Text("Checking your Nexora server over NetBird.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
