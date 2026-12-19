package io.nexora.mock

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.AuthRepository
import io.nexora.mock.auth.MockAuthRepository
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.auth.ui.AuthBackdrop
import io.nexora.mock.auth.ui.DemoSignInAccount
import io.nexora.mock.auth.ui.PasswordField
import io.nexora.mock.auth.ui.PairingScreen
import io.nexora.mock.auth.ui.SignInScreen
import io.nexora.mock.auth.ui.StartupScreen
import io.nexora.mock.design.LocalNexoraDark
import io.nexora.mock.design.LocalDashboardMotionReady
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraTheme
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.notifications.data.PersistentNotificationsRepository
import io.nexora.mock.settings.Appearance
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The management shell and its links only exist while the current session grants full access. */
@Composable
internal fun AuthenticatedApp(
    demoDashboard: DashboardViewModel,
    pairedDashboard: DashboardViewModel,
    demoAuth: MockAuthRepository,
    live: PairedAuthRepository,
    notifications: PersistentNotificationsRepository,
    development: Boolean,
    playStartup: Boolean,
    links: StateFlow<NexoraLink?>,
    onLinkHandled: (NexoraLink) -> Unit,
    updateSystemBars: (dark: Boolean) -> Unit,
) {
    val demoAccess by demoAuth.state.collectAsStateWithLifecycle()
    val liveAccess by live.state.collectAsStateWithLifecycle()
    val pairing by live.pairing.collectAsStateWithLifecycle()
    val identity by live.server.collectAsStateWithLifecycle()
    val paired = pairing != null
    val access = if (paired || !development || liveAccess is AuthState.Restoring) liveAccess else demoAccess
    val auth: AuthRepository = if (paired) live else demoAuth
    val dashboard = if (paired) pairedDashboard else demoDashboard
    val dashboardState by dashboard.state.collectAsStateWithLifecycle()
    val link by links.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var startup by remember { mutableStateOf(playStartup) }
    var busy by remember { mutableStateOf(false) }
    var demoServerAvailable by rememberSaveable { mutableStateOf(true) }
    var signInError by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var pairingOpen by rememberSaveable { mutableStateOf(false) }
    val pairingRequired = pairingOpen || (!development && !paired)
    val signedIn = access as? AuthState.SignedIn
    val pendingChange = access as? AuthState.PasswordChangeRequired
    val demoAccounts = remember(development, paired) {
        if (development && !paired) listOf(DemoSignInAccount(MockAuthRepository.DEMO_USERNAME, MockAuthRepository.DEMO_PASSWORD))
        else emptyList()
    }

    fun endSession(id: String, switch: Boolean = false) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = if (switch) auth.switchAccount(id) else auth.signOut(id)
                if (!result.success) actionError = result.message
                else signInError = null
            } finally {
                busy = false
            }
        }
    }

    val signIn: @Composable (Boolean) -> Unit = { showBrand ->
        val profile = dashboardState.profile
        key(pairing) {
        SignInScreen(
            serverName = if (paired) identity?.name ?: "Paired Nexora server" else profile?.name ?: "Home Server",
            serverAddress = pairing?.address ?: profile?.address.orEmpty().ifBlank { "192.0.2.10" },
            serverPlatform = identity?.platform ?: "Arch Linux",
            initialUsername = "",
            initialRemember = false,
            error = signInError ?: (access as? AuthState.SignedOut)?.reason,
            demoAccounts = demoAccounts,
            busy = busy,
            demoServerAvailable = demoServerAvailable,
            onDemoServerAvailableChange = { demoServerAvailable = it; signInError = null },
            onSignIn = { username, password, remember ->
                if (!busy && access is AuthState.SignedOut) {
                    busy = true
                    signInError = null
                    scope.launch {
                        try {
                            val result = auth.signIn(username, password, remember, demoServerAvailable)
                            if (!result.success) signInError = result.message
                        } finally {
                            busy = false
                        }
                    }
                }
            },
            onConfigureServer = { name, address ->
                val error = when {
                    name.isBlank() || name.length > 80 || name.any(Char::isISOControl) -> "Enter a server name up to 80 characters."
                    address.isBlank() || address.length > 255 || address.any { it.isWhitespace() || it.isISOControl() } ->
                        "Enter a hostname or IP address."
                    else -> null
                }
                if (error == null) dashboard.saveProfile(name, address)
                error
            },
            showBrand = showBrand,
            paired = paired,
            onPairServer = { signInError = null; pairingOpen = true },
        )
        }
    }

    LaunchedEffect(signedIn?.session?.id) {
        if (signedIn != null && dashboard.state.value.profile == null) {
            if (paired) dashboard.saveProfile("Server simulation", "")
            else dashboard.saveProfile("Home Server", "192.0.2.10")
        }
    }
    val darkAccess = signedIn == null || startup
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        NexoraTheme(if (signedIn == null) Appearance.Mocha else dashboardState.display.theme) {
            val useDarkBars = darkAccess || LocalNexoraDark.current
            SideEffect { updateSystemBars(useDarkBars) }
            val surface = when {
                signedIn != null -> signedIn.session.id
                pendingChange != null -> "password-change"
                pairingRequired -> "pairing"
                else -> "sign-in"
            }
            MotionDestination(
                surface, direction = if (signedIn != null && !startup) 1 else 0,
                modifier = Modifier.fillMaxSize(), duration = NexoraMotion.Smooth,
            ) {
                when {
                    signedIn != null && dashboardState.profile != null -> key(signedIn.session.id) {
                        val contentModifier = if (startup) Modifier.clearAndSetSemantics {} else Modifier
                        Box(contentModifier.fillMaxSize()) {
                            CompositionLocalProvider(LocalDashboardMotionReady provides !startup) {
                            NexoraApp(
                                dashboard, notifications, development, signedIn, demoAuth,
                                onSignOut = { endSession(signedIn.session.id) },
                                onSwitchAccount = { endSession(signedIn.session.id, switch = true) },
                                incomingLink = link.takeUnless { startup || paired },
                                onLinkHandled = onLinkHandled,
                                pairedProfile = pairing?.let {
                                    dashboardState.profile?.copy(name = identity?.name ?: "Nexora server", address = it.address)
                                },
                            )
                            }
                        }
                    }
                    pendingChange != null -> key(pendingChange.session.id) {
                        RequiredPasswordScreen(
                            pendingChange.account.username,
                            onChange = { current, replacement -> auth.changePassword(pendingChange.session.id, current, replacement).let { result ->
                                result.message.takeUnless { result.success }
                            } },
                            onSignOut = { endSession(pendingChange.session.id) },
                        )
                    }
                    !startup && access is AuthState.SignedOut -> if (pairingRequired) {
                        PairingScreen(
                            pairing, if (!paired) (liveAccess as? AuthState.SignedOut)?.reason else null,
                            verify = live::pair, forget = live::forget, onPaired = { pairingOpen = false },
                            onBack = if (development || paired) ({ pairingOpen = false }) else null,
                        )
                    } else signIn(true)
                }
            }
        }
        if (startup) {
            NexoraTheme(Appearance.Mocha) {
                StartupScreen(
                    signedIn = signedIn != null || pendingChange != null,
                    ready = when {
                        signedIn != null -> dashboardState.profile != null
                        else -> access !is AuthState.Restoring
                    },
                    onComplete = { startup = false },
                    signIn = { showBrand -> if (!pairingRequired) signIn(showBrand) },
                )
            }
        }
        actionError?.let { message ->
            NexoraTheme(Appearance.Mocha) {
                NexoraDialog(
                    onDismissRequest = { actionError = null },
                    title = { Text("Could not end session") }, text = { Text(message) },
                    confirmButton = { MotionTextButton(onClick = { actionError = null }) { Text("OK") } },
                )
            }
        }
    }
}

@Composable
private fun RequiredPasswordScreen(username: String, onChange: suspend (String, String) -> String?, onSignOut: () -> Unit) {
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Box(Modifier.fillMaxSize()) {
        AuthBackdrop(Modifier.matchParentSize())
        Column(
            Modifier.align(Alignment.Center).widthIn(max = 420.dp).fillMaxWidth().safeDrawingPadding()
                .imePadding().verticalScroll(rememberScrollState()).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Choose a new password", style = MaterialTheme.typography.headlineSmall)
            Text("Change the temporary password for $username to continue.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            PasswordField(current, { current = it; error = null }, "Temporary password", Modifier.fillMaxWidth(), enabled = !submitting)
            PasswordField(replacement, { replacement = it; error = null }, "New password", Modifier.fillMaxWidth(), newPassword = true, enabled = !submitting)
            PasswordField(confirmation, { confirmation = it; error = null }, "Confirm password", Modifier.fillMaxWidth(), newPassword = true, enabled = !submitting)
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            PrimaryButton(
                onClick = {
                    if (replacement != confirmation) {
                        error = "The passwords do not match."
                    } else {
                        submitting = true
                        scope.launch {
                            try {
                                error = onChange(current, replacement)
                            } finally {
                                submitting = false
                            }
                        }
                    }
                },
                enabled = !submitting && current.isNotEmpty() && replacement.isNotEmpty() && confirmation.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (submitting) "Saving…" else "Change password") }
            MotionTextButton(onClick = onSignOut, enabled = !submitting, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Sign out") }
        }
    }
}
