package io.nexora.mock.apps.store

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.AppKind
import io.nexora.mock.apps.data.ManageAction
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.motionPress
import io.nexora.mock.design.shadedSurface

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppManagementSheet(
    app: StoreApp,
    onDismiss: () -> Unit,
    onAction: (ManageAction) -> Unit,
    modifier: Modifier = Modifier
) {
    NexoraBottomSheet(
        onDismissRequest = onDismiss,
        modifier = modifier,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ApplicationIcon(app.iconKey, app.name)
                Text(
                    app.name, modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
            val canOpen = app.installedId != null &&
                (app.state == StoreState.Installed || app.state == StoreState.UpdateAvailable)
            ManagementActionRow("Open", ManagementGlyphs.Open, enabled = canOpen) {
                onAction(ManageAction.Open)
            }
            ManagementActionRow("App information", ManagementGlyphs.Info) { onAction(ManageAction.Info) }
            if (app.installedId != null && app.state == StoreState.UpdateAvailable) {
                ManagementActionRow("Update", ManagementGlyphs.Update) { onAction(ManageAction.Update) }
            }
            if (app.canRestart) {
                ManagementActionRow("Restart", ManagementGlyphs.Restart) { onAction(ManageAction.Restart) }
            }
            if (app.removable) {
                ManagementActionRow("Remove", ManagementGlyphs.Remove, color = StoreColors.Error) {
                    onAction(ManageAction.Remove)
                }
            }
        }
    }
}

@Composable
fun AppRemovalDialog(app: StoreApp, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val message = if (app.kind == AppKind.WebShortcut) {
        "This will remove only the ${app.name} shortcut. The website will not be affected."
    } else {
        "This will remove ${app.name} from your installed applications."
    }
    NexoraDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove ${app.name}?") },
        text = { Text(message) },
        dismissButton = {
            MotionTextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = StoreColors.Primary)
            ) { Text("Cancel") }
        },
        confirmButton = {
            MotionTextButton(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = StoreColors.Error)
            ) { Text("Remove") }
        }
    )
}

@Composable
internal fun ManagementActionRow(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    color: Color = StoreColors.Text,
    iconColor: Color = color,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier.fillMaxWidth().shadedSurface(RoundedCornerShape(12.dp), elevated = true)
            .motionPress(interactionSource, enabled = enabled)
            .clickable(
                interactionSource = interactionSource, indication = LocalIndication.current,
                enabled = enabled, role = Role.Button, onClick = onClick
            )
            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val tint = if (enabled) color else StoreColors.SecondaryText.copy(alpha = 0.55f)
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = if (enabled) iconColor else tint)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = tint)
    }
}

internal object ManagementGlyphs {
    val Open = storeLineVector("Open") {
        moveTo(13f, 4f); lineTo(20f, 4f); lineTo(20f, 11f)
        moveTo(20f, 4f); lineTo(11f, 13f)
        moveTo(10f, 5f); lineTo(5f, 5f); lineTo(5f, 19f); lineTo(19f, 19f); lineTo(19f, 14f)
    }
    val Info = storeLineVector("Information") {
        moveTo(21f, 12f)
        curveTo(21f, 17f, 17f, 21f, 12f, 21f); curveTo(7f, 21f, 3f, 17f, 3f, 12f)
        curveTo(3f, 7f, 7f, 3f, 12f, 3f); curveTo(17f, 3f, 21f, 7f, 21f, 12f); close()
        moveTo(12f, 11f); lineTo(12f, 16f)
        moveTo(12f, 7.9f); lineTo(12f, 8.1f)
    }
    val Update = storeLineVector("Update") {
        moveTo(12f, 16f); lineTo(12f, 4f)
        moveTo(7f, 9f); lineTo(12f, 4f); lineTo(17f, 9f)
        moveTo(5f, 16f); lineTo(5f, 20f); lineTo(19f, 20f); lineTo(19f, 16f)
    }
    val Restart = storeLineVector("Restart") {
        moveTo(7f, 5f); lineTo(3f, 9f); lineTo(8f, 9f)
        moveTo(3f, 9f)
        curveTo(4.3f, 5.4f, 7.9f, 3f, 12f, 3f)
        curveTo(17f, 3f, 21f, 7f, 21f, 12f); curveTo(21f, 17f, 17f, 21f, 12f, 21f)
        curveTo(8.1f, 21f, 4.8f, 18.5f, 3.5f, 15f)
    }
    val Remove = storeLineVector("Remove") {
        moveTo(4f, 6f); lineTo(20f, 6f)
        moveTo(9f, 6f); lineTo(9f, 3.5f); lineTo(15f, 3.5f); lineTo(15f, 6f)
        moveTo(6f, 6f); lineTo(7f, 20f); lineTo(17f, 20f); lineTo(18f, 6f)
        moveTo(10f, 10f); lineTo(10f, 16f)
        moveTo(14f, 10f); lineTo(14f, 16f)
    }
}
