package io.nexora.mock.apps.store

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.motionPress
import io.nexora.mock.design.shadedSurface

@Composable
fun InstalledScreen(
    apps: List<StoreApp>,
    onOpen: (String) -> Unit,
    onManage: (String) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
    onDetails: (String) -> Unit = onOpen
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item(key = "add-app") {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.CenterEnd
            ) {
                MotionTextButton(
                    onClick = onAdd,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = StoreColors.Primary)
                ) { Text("+ Add app") }
            }
        }
        if (apps.isEmpty()) {
            item(key = "empty-installed") {
                AppEmptyState(
                    title = "No apps installed",
                    message = "Browse Discover or tap Add app to save an app or shortcut.",
                    icon = null,
                    modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))
                )
            }
        }
        items(apps, key = { it.catalogId }) { app ->
            InstalledAppCard(
                app, onOpen = { onOpen(app.catalogId) }, onDetails = { onDetails(app.catalogId) },
                onManage = { onManage(app.catalogId) }, modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))
            )
        }
    }
}

@Composable
private fun InstalledAppCard(
    app: StoreApp, onOpen: () -> Unit, onDetails: () -> Unit, onManage: () -> Unit, modifier: Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier.fillMaxWidth().shadedSurface()
            .padding(start = 10.dp, top = 7.dp, end = 2.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                .motionPress(interactionSource)
                .clickable(
                    interactionSource = interactionSource, indication = LocalIndication.current,
                    role = Role.Button, onClickLabel = "View ${app.name} details", onClick = onDetails
                )
                .heightIn(min = 48.dp).padding(end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ApplicationIcon(app.iconKey, app.name, size = 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    app.name, style = MaterialTheme.typography.titleSmall, color = StoreColors.Text,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
                Text(
                    app.summary, style = MaterialTheme.typography.bodySmall, color = StoreColors.SecondaryText,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                ApplicationStatusIndicator(app.state)
            }
        }
        MotionOutlinedButton(
            onClick = onOpen,
            enabled = app.canOpenFromInstalled,
            modifier = Modifier.heightIn(min = 48.dp),
            shape = CircleShape,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = StoreColors.Primary)
        ) { Text("Open", maxLines = 1, style = MaterialTheme.typography.labelMedium) }
        MotionIconButton(onClick = onManage, modifier = Modifier.size(48.dp)) {
            Icon(
                InstalledOverflow, contentDescription = "Manage ${app.name}",
                modifier = Modifier.size(20.dp), tint = StoreColors.SecondaryText
            )
        }
    }
}

internal val StoreApp.canOpenFromInstalled: Boolean
    get() = installedId != null && when (state) {
        StoreState.Installed, StoreState.UpdateAvailable -> true
        else -> false
    }

private val InstalledOverflow = storeLineVector("More options") {
    moveTo(12f, 5.9f); lineTo(12f, 6.1f)
    moveTo(12f, 11.9f); lineTo(12f, 12.1f)
    moveTo(12f, 17.9f); lineTo(12f, 18.1f)
}
