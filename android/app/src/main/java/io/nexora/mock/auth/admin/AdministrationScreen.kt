package io.nexora.mock.auth.admin

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.auth.AdministratorAccount
import io.nexora.mock.auth.AdministratorManagementRepository
import io.nexora.mock.auth.AuthState
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraShape
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.rememberNexoraHaptics
import io.nexora.mock.design.shadedSurface
import kotlinx.coroutines.launch

private sealed interface AdministratorPage {
    data object Create : AdministratorPage
    data class Edit(val accountId: String) : AdministratorPage
    data class Reset(val accountId: String) : AdministratorPage
}

private enum class AdministratorAction(val label: String, val destructive: Boolean) {
    Revoke("Revoke sessions", true),
    Disable("Disable account", true),
    Enable("Enable account", false),
    Remove("Remove administrator", true),
}

private data class AdministratorConfirmation(val account: AdministratorAccount, val action: AdministratorAction) {
    val title: String
        get() = when (action) {
            AdministratorAction.Revoke -> "Revoke sessions for ${account.username}?"
            AdministratorAction.Disable -> "Disable ${account.username}?"
            AdministratorAction.Enable -> "Enable ${account.username}?"
            AdministratorAction.Remove -> "Remove ${account.username}?"
        }

    val message: String
        get() = when (action) {
            AdministratorAction.Revoke -> "All active sessions for this administrator will end."
            AdministratorAction.Disable -> "This administrator will be signed out and cannot sign in while the account is disabled."
            AdministratorAction.Enable -> "This administrator will be able to sign in again."
            AdministratorAction.Remove -> "This removes the administrator from Nexora and ends their active sessions."
        }
}

@Composable
internal fun AdministrationScreen(
    auth: AuthState.SignedIn,
    repository: AdministratorManagementRepository,
    modifier: Modifier = Modifier,
) = key(auth.session.id) {
    val scope = rememberCoroutineScope()
    val operation = remember { AccountOperation() }
    val listState = rememberLazyListState()
    val haptic = rememberNexoraHaptics()
    var page by remember { mutableStateOf<AdministratorPage?>(null) }
    var confirmation by remember { mutableStateOf<AdministratorConfirmation?>(null) }
    var accounts by remember { mutableStateOf<List<AdministratorAccount>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    val sessionId = auth.session.id

    suspend fun refresh() {
        loading = true
        loadError = null
        try {
            authRequest { repository.administrators(sessionId) }.fold(
                onSuccess = { accounts = it },
                onFailure = { loadError = "Could not load administrators. Try again." },
            )
        } finally {
            loading = false
        }
    }

    fun backToList() {
        if (!operation.busy) {
            operation.clearFeedback()
            page = null
        }
    }

    LaunchedEffect(repository, sessionId) { refresh() }
    BackHandler(enabled = page != null, onBack = ::backToList)

    val selectedPage = page
    MotionDestination(selectedPage, direction = if (selectedPage == null) -1 else 1, modifier = modifier) {
        if (selectedPage != null) {
            val account = when (selectedPage) {
                AdministratorPage.Create -> null
                is AdministratorPage.Edit -> accounts?.firstOrNull { it.id == selectedPage.accountId }
                is AdministratorPage.Reset -> accounts?.firstOrNull { it.id == selectedPage.accountId }
            }

            if (selectedPage != AdministratorPage.Create && account == null) {
                AccountPage(Modifier) {
                    AccountNote("This administrator is no longer available.")
                    MotionTextButton(onClick = { page = null }) { Text("Back to administrators") }
                }
            } else {
                AdministratorForm(
                    modifier = Modifier,
                    account = account,
                    reset = selectedPage is AdministratorPage.Reset,
                    operation = operation,
                    onBack = ::backToList,
                    onSubmit = { name, username, password, requireChange, onCommitted ->
                        scope.launch {
                            operation.perform(
                                failureMessage = when (selectedPage) {
                                    AdministratorPage.Create -> "Could not create the administrator. Try again."
                                    is AdministratorPage.Edit -> "Could not save the administrator. Try again."
                                    is AdministratorPage.Reset -> "Could not reset the password. Try again."
                                },
                                request = {
                                    when (selectedPage) {
                                        AdministratorPage.Create -> repository.add(sessionId, name, username, password, requireChange)
                                        is AdministratorPage.Edit -> repository.edit(sessionId, selectedPage.accountId, name, username)
                                        is AdministratorPage.Reset ->
                                            repository.resetPassword(sessionId, selectedPage.accountId, password, requireChange)
                                    }
                                },
                                onSuccess = {
                                    onCommitted()
                                    haptic(HapticFeedbackType.Confirm)
                                    page = null
                                    refresh()
                                },
                            )
                        }
                    },
                )
            }
        } else {
            AccountListPage(Modifier, listState) {
                item { AccountFormTitle("Administration") }
                val shownAccounts = accounts
                if (shownAccounts != null) {
                    item { AdministratorCount(shownAccounts.size) }
                    if (shownAccounts.isEmpty()) item { AccountNote("Administrators are unavailable for this session.") }
                    val activeCount = shownAccounts.count { it.enabled }
                    items(shownAccounts, key = { it.id }) { account ->
                        val self = account.id == auth.account.id
                        val soleActiveAccount = account.enabled && activeCount == 1
                        AdministratorRow(
                            account = account,
                            self = self,
                            soleActiveAccount = soleActiveAccount,
                            actionsEnabled = !operation.busy && !loading,
                            onEdit = {
                                operation.clearFeedback()
                                page = AdministratorPage.Edit(account.id)
                            },
                            onReset = {
                                operation.clearFeedback()
                                page = AdministratorPage.Reset(account.id)
                            },
                            onAction = { confirmation = AdministratorConfirmation(account, it) },
                            modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement),
                        )
                    }
                    if (shownAccounts.isNotEmpty()) item {
                        AccountPrimaryAction(
                            label = "Add administrator",
                            enabled = !operation.busy && !loading,
                            glyph = AccountGlyph.Plus,
                        ) {
                            operation.clearFeedback()
                            page = AdministratorPage.Create
                        }
                    }
                }
                if (operation.feedback != null || operation.busy || loading) {
                    item(key = "feedback") {
                        Column(Modifier.animateItem(placementSpec = NexoraMotion.placement)) {
                            AccountFeedback(operation.feedback, operation.busy || loading)
                        }
                    }
                }
                loadError?.let { message ->
                    item {
                        Column {
                            AccountNote(message)
                            MotionTextButton(onClick = { scope.launch { refresh() } }, enabled = !loading && !operation.busy) { Text("Retry") }
                        }
                    }
                }
            }
        }
    }

    confirmation?.let { pending ->
        ConfirmAccountAction(
            title = pending.title, message = pending.message, action = pending.action.label,
            onDismiss = { confirmation = null }, destructive = pending.action.destructive,
        ) {
            confirmation = null
            scope.launch {
                operation.perform(
                    failureMessage = "Could not update the administrator. Try again.",
                    request = {
                        val accountId = pending.account.id
                        when (pending.action) {
                            AdministratorAction.Revoke -> repository.revokeSessions(sessionId, accountId)
                            AdministratorAction.Disable -> repository.setEnabled(sessionId, accountId, false)
                            AdministratorAction.Enable -> repository.setEnabled(sessionId, accountId, true)
                            AdministratorAction.Remove -> repository.remove(sessionId, accountId)
                        }
                    },
                    onSuccess = {
                        haptic(HapticFeedbackType.Confirm)
                        refresh()
                    },
                )
            }
        }
    }
}

@Composable
private fun AdministratorCount(count: Int) {
    val label = if (count == 1) "1 administrator" else "$count administrators"
    Surface(
        modifier = Modifier.shadedSurface(NexoraShape.Small, elevated = true),
        color = Color.Transparent,
        shape = NexoraShape.Small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AccountIcon(AccountGlyph.People, Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdministratorRow(
    account: AdministratorAccount,
    self: Boolean,
    soleActiveAccount: Boolean,
    actionsEnabled: Boolean,
    onEdit: () -> Unit,
    onReset: () -> Unit,
    onAction: (AdministratorAction) -> Unit,
    modifier: Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val canRestrictAccount = !self && !soleActiveAccount
    ShadedCard(modifier.fillMaxWidth(), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(start = 12.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(42.dp).shadedSurface(CircleShape, elevated = true),
                contentAlignment = Alignment.Center,
            ) { AccountIcon(AccountGlyph.Person) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(account.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("@${account.username}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    AccountLabel(if (account.enabled) "Active" else "Disabled", dot = true, subdued = !account.enabled)
                    if (self) AccountLabel("You")
                }
            }
            MotionIconButton(onClick = { expanded = true }, enabled = actionsEnabled) {
                Icon(painterResource(R.drawable.ic_more), "Actions for ${account.username}", Modifier.size(20.dp))
            }
        }
    }
    if (expanded && actionsEnabled) {
        NexoraBottomSheet(onDismissRequest = { expanded = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(
                    account.displayName,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
                DropdownMenuItem(
                    text = { Text("Edit account") },
                    onClick = { expanded = false; onEdit() },
                )
                if (!self) {
                    DropdownMenuItem(
                        text = { Text("Reset password") },
                        onClick = { expanded = false; onReset() },
                    )
                    DropdownMenuItem(
                        text = { Text(AdministratorAction.Revoke.label) },
                        onClick = { expanded = false; onAction(AdministratorAction.Revoke) },
                    )
                    val toggle = if (account.enabled) AdministratorAction.Disable else AdministratorAction.Enable
                    DropdownMenuItem(
                        text = { Text(toggle.label) },
                        enabled = canRestrictAccount,
                        onClick = { expanded = false; onAction(toggle) },
                    )
                    DropdownMenuItem(
                        text = { Text(AdministratorAction.Remove.label, color = MaterialTheme.colorScheme.error) },
                        enabled = canRestrictAccount,
                        onClick = { expanded = false; onAction(AdministratorAction.Remove) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun AccountLabel(text: String, dot: Boolean = false, subdued: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val tint = if (subdued) scheme.onSurfaceVariant else scheme.onSurface
    Row(
        Modifier.background(scheme.surfaceVariant, NexoraShape.Pill).padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (dot) Box(Modifier.size(6.dp).background(tint, CircleShape))
        Text(text, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}
