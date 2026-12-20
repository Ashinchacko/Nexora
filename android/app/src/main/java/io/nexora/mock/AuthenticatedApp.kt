package io.nexora.mock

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
import io.nexora.mock.notifications.data.PersistentNotificationsRepository
import io.nexora.mock.monitoring.stampLabel
import io.nexora.mock.settings.Appearance
import kotlinx.coroutines.delay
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
    }

    fun reconnect() {
        if (busy) return
        auth.beginChecking()
        scope.launch { auth.refresh() }
    }

    fun changeServer() {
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
                                    onReconnect = ::reconnect,
                                    onSignOut = { endSession(signedIn.session.id) },
                                    onChangeServer = ::changeServer,
                                    onForgetServer = { confirmForget = true },
                                    incomingLink = link.takeUnless { startup },
                                    onLinkHandled = onLinkHandled,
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
                            onBack = if (changingServer && paired != null) ({
                                auth.beginChecking()
                                changingServer = false
                                scope.launch { auth.refresh() }
                            }) else null,
                        )
                        access is AuthState.SignedOut -> signIn(true)
                        else -> ConnectionRecovery(
                            reason = (access as? AuthState.ConnectionLost)?.reason,
                            lastReadings = recoverySession?.takeIf { it == auth.cachedSessionId() }
                                ?.let(dashboard.metrics::cachedReadings).orEmpty(),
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
    reason: String?, lastReadings: List<OfflineReading>,
    onRetry: () -> Unit, onChangeServer: () -> Unit, onForget: () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        AuthBackdrop(Modifier.matchParentSize())
        Column(Modifier.align(Alignment.Center).widthIn(max = 420.dp).fillMaxWidth().safeDrawingPadding()
            .verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NexoraWordmark(Modifier.size(132.dp, 32.dp))
            Text(if (reason == null) "Verifying saved connection" else "Connection lost",
                style = MaterialTheme.typography.headlineSmall)
            if (reason != null) {
                Text(reason, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
