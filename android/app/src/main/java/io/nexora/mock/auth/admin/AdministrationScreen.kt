package io.nexora.mock.auth.admin

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.nexora.mock.auth.AdministratorChange
import io.nexora.mock.auth.AdministratorDevice
import io.nexora.mock.auth.AdministratorDirectory
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.ManagedAdministrator
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraRefreshBox
import io.nexora.mock.design.NexoraShape
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.monitoring.stampLabel
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class ManagementConfirmation(val title: String, val details: String, val change: AdministratorChange)

@Composable
internal fun AdministrationScreen(
    auth: AuthState.SignedIn,
    modifier: Modifier = Modifier,
    load: (suspend () -> AdministratorDirectory)? = null,
    change: (suspend (AdministratorChange, String) -> Unit)? = null,
) = key(auth.session.id) {
    val scope = rememberCoroutineScope()
    var directory by remember { mutableStateOf<AdministratorDirectory?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var manualRefresh by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<String?>(null) }
    var action by remember { mutableStateOf<ManagementConfirmation?>(null) }
    var actionIssue by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var addInstruction by rememberSaveable { mutableStateOf(false) }

    fun refreshDirectory() {
        if (load == null || loading || manualRefresh || working) return
        manualRefresh = true
        refresh++
    }

    LaunchedEffect(auth.session.id, refresh) {
        val fetch = load ?: return@LaunchedEffect
        while (true) {
            loading = true
            try {
                directory = fetch()
                issue = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                issue = failure.message ?: "Administration could not be loaded."
            } finally {
                loading = false
                manualRefresh = false
            }
            delay(10_000)
        }
    }

    val data = directory
    val selected = data?.accounts?.find { it.id == selectedId }
    BackHandler(enabled = selected != null) { if (!working) selectedId = null }
    MotionDestination(selected?.id, direction = if (selected == null) -1 else 1, modifier = modifier.fillMaxSize()) {
        if (selected != null && data != null) {
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    AccountFormTitle(selected.displayName, onBack = { selectedId = null }, backEnabled = !working)
                }
                NexoraRefreshBox(manualRefresh, ::refreshDirectory, Modifier.weight(1f),
                    enabled = load != null && !loading && !working) {
                    AccountListPage(Modifier, rememberLazyListState()) {
                        item {
                            AccountNote(if (selected.active) "@${selected.username}" else "Pending invitation for @${selected.username}")
                        }
                        item {
                            ShadedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Account", style = MaterialTheme.typography.titleMedium)
                                    AccountNote("Created ${dateLabel(selected.createdAt)}")
                                    selected.expiresAt?.let { AccountNote("Invitation expires ${dateLabel(it)}") }
                                    if (selected.active) AccountNote("Last active ${dateLabel(selected.lastActiveAt)}")
                                }
                            }
                        }
                        if (selected.active) {
                            item { Text("Registered devices", style = MaterialTheme.typography.titleMedium) }
                            if (selected.devices.isEmpty()) item { AccountNote("No registered devices yet.") }
                            items(selected.devices, key = AdministratorDevice::id) { device ->
                                DeviceRow(device, revoke = if (!device.revoked && change != null && issue == null) {
                                    {
                                        actionIssue = null
                                        action = ManagementConfirmation("Revoke device access?",
                                            "This ends the device’s Nexora sessions. SSH access is managed on the server.",
                                            AdministratorChange.RevokeDevice(selected.id, device.id))
                                    }
                                } else null)
                            }
                        }
                        item {
                            val lastActive = selected.active && data.accounts.count { it.active } <= 1
                            if (lastActive) AccountNote("At least one active administrator is required.")
                            else if (change != null && issue == null) MotionTextButton({
                                actionIssue = null
                                action = if (selected.active) ManagementConfirmation("Remove administrator?",
                                    "This ends all Nexora sessions for @${selected.username} and removes their account.",
                                    AdministratorChange.Remove(selected.id))
                                else ManagementConfirmation("Revoke invitation?",
                                    "The enrollment code for @${selected.username} will stop working.",
                                    AdministratorChange.Remove(selected.id))
                            }, enabled = !working) { Text(if (selected.active) "Remove administrator" else "Revoke invitation") }
                        }
                        issue?.let { item { AdministrationError(it, ::refreshDirectory) } }
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    AccountFormTitle("Administration")
                }
                NexoraRefreshBox(manualRefresh, ::refreshDirectory, Modifier.weight(1f),
                    enabled = load != null && !loading && !working) {
                    AccountListPage(Modifier, rememberLazyListState()) {
                        data?.let { snapshot ->
                            item { AdministratorCount(snapshot.accounts.size) }
                            items(snapshot.accounts, key = ManagedAdministrator::id) { account ->
                                AdministratorRow(account, account.id == snapshot.currentId) { selectedId = account.id }
                            }
                        }
                        when {
                            load == null -> item { AccountNote("Administrator management is available on a paired server.") }
                            issue != null -> item { AdministrationError(issue.orEmpty(), ::refreshDirectory) }
                            data == null -> item { AccountNote("Checking administrators…") }
                        }
                        if (load != null) item { MotionTextButton({ addInstruction = true }) { Text("Add administrator") } }
                    }
                }
            }
        }
    }

    if (addInstruction) NexoraDialog(
        onDismissRequest = { addInstruction = false },
        title = { Text("Add administrator") },
        text = { Text("On the server, open the Nexora installer and choose Add administrator. Have the new administrator connect to NetBird and scan the invitation QR code.") },
        confirmButton = { MotionTextButton({ addInstruction = false }) { Text("Done") } },
    )

    action?.let { confirmation ->
        var password by remember(confirmation) { mutableStateOf("") }
        NexoraDialog(
            onDismissRequest = { if (!working) action = null },
            title = { Text(confirmation.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(confirmation.details)
                    OutlinedTextField(password, { password = it.take(512); actionIssue = null },
                        Modifier.fillMaxWidth(), enabled = !working, singleLine = true,
                        label = { Text("Your administrator password") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    actionIssue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                MotionTextButton({
                    val submit = change ?: return@MotionTextButton
                    val entered = password
                    password = ""
                    working = true
                    scope.launch {
                        try {
                            submit(confirmation.change, entered)
                            if (confirmation.change is AdministratorChange.Remove) selectedId = null
                            action = null
                            refresh++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            actionIssue = failure.message ?: "The server could not confirm the change."
                        } finally {
                            working = false
                        }
                    }
                }, enabled = !working && password.toByteArray().size in 1..512) { Text(if (working) "Checking…" else "Confirm") }
            },
            dismissButton = { MotionTextButton({ action = null }, enabled = !working) { Text("Cancel") } },
        )
    }
}

@Composable
private fun AdministratorRow(account: ManagedAdministrator, current: Boolean, onClick: () -> Unit) {
    ShadedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(40.dp).shadedSurface(CircleShape, elevated = true),
                contentAlignment = Alignment.Center) { AccountIcon(AccountGlyph.Person) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(account.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("@${account.username}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AccountLabel(if (account.active) "Active" else "Pending", dot = account.active)
                    if (current) AccountLabel("You")
                }
                if (account.active) AccountNote("${account.devices.count { !it.revoked }} registered devices")
            }
            AccountIcon(AccountGlyph.Arrow)
        }
    }
}

@Composable
private fun DeviceRow(device: AdministratorDevice, revoke: (() -> Unit)?) {
    ShadedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AccountIcon(AccountGlyph.Device)
                Text(device.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (device.current) AccountLabel("This device")
                else if (device.revoked) AccountLabel("Revoked", subdued = true)
            }
            AccountNote("Last active ${dateLabel(device.lastActiveAt)}")
            AccountNote("Registered ${dateLabel(device.createdAt)}")
            if (device.sessionCount >= 0) AccountNote("${device.sessionCount} active sessions")
            if (revoke != null) MotionTextButton(revoke) { Text("Revoke device access") }
        }
    }
}

@Composable
private fun AdministrationError(issue: String, retry: () -> Unit) {
    ShadedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Administration unavailable", style = MaterialTheme.typography.titleMedium)
            AccountNote(issue)
            MotionTextButton(retry) { Text("Retry") }
        }
    }
}

private fun dateLabel(seconds: Long): String =
    if (seconds in 1..253_402_300_799L) stampLabel.format(Instant.ofEpochSecond(seconds)) else "unknown"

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
