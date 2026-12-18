package io.nexora.mock.auth.admin

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.nexora.mock.auth.AdministratorManagementRepository
import io.nexora.mock.auth.AuthSession
import io.nexora.mock.auth.AuthState
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraShape
import io.nexora.mock.design.SectionTitle
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.rememberNexoraHaptics
import io.nexora.mock.design.shadedSurface
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

private sealed interface SessionRevocation {
    data object OtherSessions : SessionRevocation
    data class Single(val sessionId: String) : SessionRevocation
}

@Composable
internal fun AccountScreen(
    auth: AuthState.SignedIn,
    serverName: String,
    repository: AdministratorManagementRepository,
    onSignOut: () -> Unit,
    onSwitchAccount: () -> Unit,
    modifier: Modifier = Modifier,
) = key(auth.session.id) {
    val scope = rememberCoroutineScope()
    val operation = remember { AccountOperation() }
    val listState = rememberLazyListState()
    val haptic = rememberNexoraHaptics()
    var changingPassword by remember { mutableStateOf(false) }
    var revocation by remember { mutableStateOf<SessionRevocation?>(null) }
    var sessions by remember { mutableStateOf<List<AuthSession>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var sessionLoadError by remember { mutableStateOf<String?>(null) }
    val sessionId = auth.session.id

    suspend fun refreshSessions() {
        loading = true
        sessionLoadError = null
        try {
            authRequest { repository.sessions(sessionId) }.fold(
                onSuccess = { sessions = it },
                onFailure = { sessionLoadError = "Could not load active sessions. Try again." },
            )
        } finally {
            loading = false
        }
    }

    LaunchedEffect(repository, sessionId) { refreshSessions() }
    BackHandler(enabled = changingPassword) {
        if (!operation.busy) {
            operation.clearFeedback()
            changingPassword = false
        }
    }

    MotionDestination(changingPassword, direction = if (changingPassword) 1 else -1, modifier = modifier) {
        if (changingPassword) {
            ChangeAccountPasswordForm(Modifier, operation) { current, new, onCommitted ->
                scope.launch {
                    operation.perform(
                        failureMessage = "Could not change your password. Try again.",
                        request = { repository.changePassword(sessionId, current, new) },
                        onSuccess = {
                            onCommitted()
                            haptic(HapticFeedbackType.Confirm)
                            changingPassword = false
                            refreshSessions()
                        },
                    )
                }
            }
        } else {
            AccountListPage(Modifier, listState) {
                item { SectionTitle("Signed-in account") }
                item {
                    AccountInformationCard(
                        glyph = AccountGlyph.Person,
                        title = auth.account.displayName,
                        detail = "@${auth.account.username}",
                    )
                }
                item { SectionTitle("Connected server") }
                item { AccountInformationCard(glyph = AccountGlyph.Server, title = serverName, detail = "Offline demo profile") }
                item {
                    AccountInformationCard(
                        glyph = AccountGlyph.Lock, title = "Change password",
                        onClick = {
                            operation.clearFeedback()
                            changingPassword = true
                        }.takeIf { !operation.busy },
                    )
                }
                item { SectionTitle("Active sessions") }
                val currentSessions = sessions
                if (currentSessions != null) {
                    if (currentSessions.isEmpty()) item { AccountNote("No active sessions are available.") }
                    items(currentSessions.sortedByDescending { it.id == sessionId }, key = { it.id }) { session ->
                        val current = session.id == sessionId
                        AccountSessionRow(
                            session = session, current = current, enabled = !loading && !operation.busy,
                            modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement),
                            onRevoke = { revocation = SessionRevocation.Single(session.id) },
                        )
                    }
                }
                item {
                    MotionOutlinedButton(
                        onClick = { revocation = SessionRevocation.OtherSessions },
                        modifier = Modifier.fillMaxWidth(), shape = NexoraShape.Small,
                        enabled = !loading && !operation.busy && currentSessions.orEmpty().any { it.id != sessionId },
                    ) { Text("Revoke other sessions") }
                }
                if (operation.feedback != null || operation.busy || loading) {
                    item(key = "feedback") {
                        Column(Modifier.animateItem(placementSpec = NexoraMotion.placement)) {
                            AccountFeedback(operation.feedback, operation.busy || loading)
                        }
                    }
                }
                sessionLoadError?.let { message ->
                    item {
                        Column {
                            AccountNote(message)
                            MotionTextButton(onClick = { scope.launch { refreshSessions() } }, enabled = !loading && !operation.busy) { Text("Retry") }
                        }
                    }
                }
                item {
                    MotionOutlinedButton(
                        onClick = onSwitchAccount, modifier = Modifier.fillMaxWidth(),
                        enabled = !operation.busy, shape = NexoraShape.Small,
                    ) { Text("Switch account") }
                }
                item {
                    MotionOutlinedButton(
                        onClick = onSignOut, modifier = Modifier.fillMaxWidth(),
                        enabled = !operation.busy, shape = NexoraShape.Small,
                    ) { Text("Sign out") }
                }
            }
        }
    }

    revocation?.let { expected ->
        val all = expected == SessionRevocation.OtherSessions
        ConfirmAccountAction(
            title = if (all) "Revoke other sessions?" else "Revoke this session?",
            message = if (all) "Your other sessions will end. This device will stay signed in."
            else "This session will end and this device will stay signed in.",
            action = if (all) "Revoke other sessions" else "Revoke session",
            onDismiss = { revocation = null }, destructive = true,
        ) {
            revocation = null
            scope.launch {
                operation.perform(
                    failureMessage = "Could not revoke the session. Try again.",
                    request = {
                        when (expected) {
                            SessionRevocation.OtherSessions -> repository.revokeSessions(sessionId, auth.account.id)
                            is SessionRevocation.Single -> repository.revokeSession(sessionId, expected.sessionId)
                        }
                    },
                    onSuccess = {
                        haptic(HapticFeedbackType.Confirm)
                        refreshSessions()
                    },
                )
            }
        }
    }
}

@Composable
private fun AccountInformationCard(glyph: AccountGlyph, title: String, detail: String? = null, onClick: (() -> Unit)? = null) {
    val content: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            AccountBadge(glyph)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (onClick != null) AccountIcon(AccountGlyph.Arrow, Modifier.size(16.dp))
        }
    }
    val border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    if (onClick == null) {
        ShadedCard(Modifier.fillMaxWidth(), border = border) { content() }
    } else {
        ShadedCard(onClick, Modifier.fillMaxWidth(), border = border) { content() }
    }
}

@Composable
private fun AccountBadge(glyph: AccountGlyph) {
    Box(
        Modifier.size(38.dp).shadedSurface(NexoraShape.Small, elevated = true),
        contentAlignment = Alignment.Center,
    ) {
        AccountIcon(glyph, Modifier.size(20.dp))
    }
}

@Composable
private fun AccountSessionRow(session: AuthSession, current: Boolean, enabled: Boolean, modifier: Modifier, onRevoke: () -> Unit) {
    val expiry = remember(session.expiresAt) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(session.expiresAt))
    }
    ShadedCard(
        modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            AccountBadge(AccountGlyph.Device)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (current) "This device" else if (session.remembered) "Remembered session" else "Session",
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                )
                Text("Expires $expiry", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (current) AccountLabel("Current session")
                else MotionTextButton(onClick = onRevoke, enabled = enabled) { Text("Revoke session") }
            }
        }
    }
}

@Composable
private fun ChangeAccountPasswordForm(
    modifier: Modifier,
    operation: AccountOperation,
    onSubmit: (current: String, new: String, onCommitted: () -> Unit) -> Unit,
) {
    val focus = LocalFocusManager.current
    val currentPassword = remember { TextFieldState() }
    val newPassword = remember { TextFieldState() }
    val confirmation = remember { TextFieldState() }
    val enabled = !operation.busy

    AccountPage(modifier) {
        AccountFormTitle("Change password")
        AccountPasswordField("Current password", currentPassword, enabled)
        AccountPasswordField("New password", newPassword, enabled, supportingText = PasswordLengthHint)
        AccountPasswordField("Confirm new password", confirmation, enabled, ImeAction.Done)
        AccountNote("Changing your demo password ends your other sessions.")
        AccountFeedback(operation.feedback, operation.busy)
        AccountPrimaryAction("Change password", enabled) {
            val error = if (currentPassword.text.isEmpty()) "Enter your current password."
            else validateAccountPassword(newPassword.text, confirmation.text)
            if (error != null) {
                operation.showError(error)
            } else {
                focus.clearFocus()
                onSubmit(currentPassword.text.toString(), newPassword.text.toString()) {
                    currentPassword.clearText()
                    newPassword.clearText()
                    confirmation.clearText()
                }
            }
        }
    }
}
