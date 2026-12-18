package io.nexora.mock.apps.store

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.motionPress
import io.nexora.mock.design.shadedSurface

@Composable
fun UpdatesScreen(
    apps: List<StoreApp>,
    onUpdate: (String) -> Unit,
    onUpdateAll: () -> Unit,
    modifier: Modifier = Modifier,
    recentlyUpdated: List<StoreApp> = emptyList()
) {
    val rows = apps.filter { it.canStartUpdate || it.state == StoreState.Updating }
    val recent = recentlyUpdated.filter { it.installedId != null && it.state == StoreState.Installed }
    val available = rows.count { it.canStartUpdate }
    val updating = rows.size - available
    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier.width(minOf(maxWidth, 640.dp)),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (rows.isEmpty()) {
                item(key = "empty-updates") {
                    AppEmptyState(
                        title = "You're up to date",
                        message = "No updates are available right now.",
                        icon = null,
                        modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))
                    )
                }
            } else {
                item(key = "update-summary") {
                    Row(
                        modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val countLabel = when {
                            available == 1 -> "1 app can be updated"
                            available > 1 -> "$available apps can be updated"
                            updating == 1 -> "1 app is updating"
                            else -> "$updating apps are updating"
                        }
                        Text(countLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            color = StoreColors.SecondaryText)
                        if (available > 0) {
                            PrimaryButton(onClick = onUpdateAll) { Text("Update all") }
                        }
                    }
                }
                items(rows, key = { "app:${it.catalogId}" }) { app ->
                    UpdateRow(app, onUpdate = { onUpdate(app.catalogId) }, modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)))
                }
            }
            if (recent.isNotEmpty()) {
                item(key = "recent-updates") { SectionHeading("Recently updated", modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
                items(recent, key = { "app:${it.catalogId}" }) { app ->
                    UpdateRow(app, onUpdate = {}, modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)))
                }
            }
        }
    }
}

@Composable
private fun UpdateRow(app: StoreApp, onUpdate: () -> Unit, modifier: Modifier) {
    val current = app.version?.takeIf(String::isNotBlank)
    val available = app.availableVersion?.takeIf(String::isNotBlank)
    val versions = when {
        current != null && available != null -> "Demo version $current → $available"
        available != null -> "Demo update available: $available"
        current != null -> "Demo version $current"
        else -> if (app.state == StoreState.Installed) "Installed" else null
    }
    Row(
        modifier = modifier.fillMaxWidth().shadedSurface()
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ApplicationIcon(app.iconKey, app.name, size = 40.dp)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                app.name, style = MaterialTheme.typography.titleSmall, color = StoreColors.Text,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (versions != null) {
                Text(
                    versions, style = MaterialTheme.typography.bodySmall, color = StoreColors.SecondaryText,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
        when (app.state) {
            StoreState.Installed -> ApplicationStatusIndicator(StoreState.Installed)
            StoreState.Updating -> InstallButton(state = StoreState.Updating, progress = app.progress, onClick = onUpdate)
            else -> {
                val interactionSource = remember { MutableInteractionSource() }
                FilledTonalButton(
                    onClick = onUpdate,
                    modifier = Modifier.heightIn(min = 48.dp).motionPress(interactionSource),
                    interactionSource = interactionSource,
                    shape = CircleShape,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = StoreColors.Primary.copy(alpha = 0.18f),
                        contentColor = StoreColors.Primary
                    )
                ) { Text("Update", style = MaterialTheme.typography.labelMedium) }
            }
        }
    }
}

private val StoreApp.canStartUpdate: Boolean
    get() = state == StoreState.UpdateAvailable || (state == StoreState.Failed && availableVersion != null)
