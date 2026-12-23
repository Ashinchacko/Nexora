package io.nexora.mock.apps.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.shadedSurface
import kotlinx.coroutines.CancellationException

@Composable
internal fun ImmichSetupScreen(
    snapshot: DiscoverSnapshot,
    verified: Boolean,
    busy: Boolean,
    validation: DiscoverSnapshot?,
    issue: String?,
    statusHint: String?,
    checkDrive: suspend (ImmichSetup) -> DiscoverSnapshot,
    back: () -> Unit,
    install: (ImmichSetup) -> Unit,
) {
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var checkAttempt by remember { mutableIntStateOf(0) }
    var preview by remember(selectedId) { mutableStateOf<DiscoverSnapshot?>(null) }
    var previewFailed by remember(selectedId) { mutableStateOf(false) }
    val selected = snapshot.mounts.firstOrNull { it.id == selectedId }
    val needsStorageAccess = selected?.needsStorageAccess == true
    val setup = selected?.takeIf { it.installPath != null || it.needsStorageAccess }?.let { ImmichSetup(it.id) }
        ?.takeIf { it.validFor(snapshot.mounts) }
    val latestCheck by rememberUpdatedState(checkDrive)

    LaunchedEffect(setup, verified, checkAttempt, needsStorageAccess) {
        preview = null
        previewFailed = false
        if (verified && setup != null && !needsStorageAccess) {
            try {
                preview = latestCheck(setup)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                previewFailed = true
            }
        }
    }
    val currentCheck = validation ?: preview
    val checks = currentCheck?.checks ?: snapshot.checks
    val blocked = checks.firstOrNull { it.required && !it.ok }
    val canInstall = verified && !busy && setup != null &&
        (needsStorageAccess || preview?.ok == true && preview?.port != null && blocked == null)

    DiscoverPage("Set up Immich", back) {
        val compatibility = when {
            !verified -> statusHint ?: "Checking server status..."
            selectedId != null && setup == null -> "Select a compatible drive"
            needsStorageAccess -> "Administrator authorization required"
            previewFailed -> "Could not check this drive"
            blocked != null -> "Setup needs attention"
            setup != null && preview == null -> "Checking selected drive..."
            currentCheck?.ok == false -> "Setup needs attention"
            setup != null && preview?.port == null -> "Assigned port unavailable"
            setup != null -> "Ready to install"
            else -> "Server compatibility checked"
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(compatibility, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (checks.isNotEmpty()) MotionTextButton({ expanded = !expanded }) {
                Text(if (expanded) "Hide details" else "Details")
            }
        }
        if (needsStorageAccess) {
            DiscoverSecondary("Authorize Nexora to prepare an app folder on this drive. Existing data stays in place.")
        } else blocked?.message?.takeIf { it.isNotBlank() }?.let { DiscoverSecondary(it) }
        if (expanded) checks.forEach { check ->
            DiscoverSecondary(listOf(check.name, check.message).filter(String::isNotBlank).joinToString(" · "))
        }

        Text("Installation drive", style = MaterialTheme.typography.titleMedium)
        if (snapshot.mounts.isEmpty()) DiscoverSecondary("No compatible mounted storage is available.")
        snapshot.mounts.forEach { drive ->
            val checked = drive.id == selectedId
            val suitable = drive.database && (drive.installPath != null || drive.needsStorageAccess)
            Row(
                Modifier.fillMaxWidth().shadedSurface().selectable(
                    selected = checked, enabled = verified && !busy && suitable,
                    role = Role.RadioButton, onClick = { selectedId = drive.id },
                ).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RadioButton(checked, onClick = null, enabled = verified && !busy && suitable)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(drive.name, style = MaterialTheme.typography.titleSmall)
                    val available = drive.availableBytes?.let { formatBytes(it) + " available" } ?: "Capacity unavailable"
                    DiscoverSecondary(available)
                    if (!suitable) DiscoverSecondary("No writable application location is available on this drive.")
                }
            }
        }
        if (selected != null) {
            if (selected.ssd == false) DiscoverSecondary("An SSD can improve database performance.")
            val path = currentCheck?.installPath ?: selected.installPath
            path?.let { DiscoverSecondary("Location · $it") }
            val port = currentCheck?.port
            if (port != null) DiscoverSecondary("Host port · $port")
            else if (verified && !needsStorageAccess && !previewFailed && currentCheck == null) DiscoverSecondary("Checking host port availability...")
        }
        validation?.message?.takeIf { message -> message.isNotBlank() && message != blocked?.message }
            ?.let { DiscoverSecondary(it) }
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (setup != null && !needsStorageAccess && (previewFailed || preview?.ok == false || validation != null)) {
            MotionTextButton({ checkAttempt++ }, enabled = verified && !busy) { Text("Retry compatibility check") }
        }
        PrimaryButton({ setup?.let(install) }, enabled = canInstall, modifier = Modifier.fillMaxWidth()) {
            Text("Install Immich")
        }
    }
}
