package io.nexora.mock.apps.store

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.AppCategory
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.design.LocalNexoraMotionEnabled
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.motionPress
import io.nexora.mock.design.shadedSurface

@Composable
fun ApplicationListItem(
    app: StoreApp,
    onOpen: () -> Unit,
    onInstall: () -> Unit,
    modifier: Modifier = Modifier,
    onLaunch: () -> Unit = onOpen
) {
    Row(
        modifier = modifier.fillMaxWidth().shadedSurface()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val interactionSource = remember { MutableInteractionSource() }
        Row(
            modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                .motionPress(interactionSource)
                .clickable(
                    interactionSource = interactionSource, indication = LocalIndication.current,
                    role = Role.Button, onClickLabel = "View ${app.name} details", onClick = onOpen
                )
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ApplicationIcon(app.iconKey, app.name, size = 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(app.name, style = MaterialTheme.typography.titleSmall, color = StoreColors.Text,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(app.category.label, style = MaterialTheme.typography.labelSmall, color = StoreColors.SecondaryText,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(app.summary, style = MaterialTheme.typography.bodySmall, color = StoreColors.SecondaryText,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        InstallButton(
            state = app.state,
            progress = app.progress,
            onClick = if (app.state == StoreState.Installed || app.state == StoreState.UpdateAvailable) onLaunch else onInstall
        )
    }
}

@Composable
fun CategoryListItem(category: AppCategory, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier.fillMaxWidth().shadedSurface()
            .motionPress(interactionSource)
            .clickable(
                interactionSource = interactionSource, indication = LocalIndication.current,
                role = Role.Button, onClick = onClick
            )
            .heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier.size(36.dp).shadedSurface(RoundedCornerShape(9.dp), elevated = true),
            contentAlignment = Alignment.Center
        ) {
            Icon(categoryIconFor(category), contentDescription = null, tint = StoreColors.Primary,
                modifier = Modifier.size(20.dp))
        }
        Text(category.label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            color = StoreColors.Text)
        Icon(ComponentGlyphs.Chevron, contentDescription = null, tint = StoreColors.SecondaryText,
            modifier = Modifier.size(18.dp))
    }
}

@Composable
fun ApplicationIdentityHeader(app: StoreApp, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        ApplicationIcon(app.iconKey, app.name, size = 72.dp)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(app.name, modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall, color = StoreColors.Text)
            Text(app.category.label, style = MaterialTheme.typography.labelMedium, color = StoreColors.Primary)
            Text(app.summary, style = MaterialTheme.typography.bodyMedium, color = StoreColors.SecondaryText)
        }
    }
}


/** Small leading glyphs for application information rows. */
internal object InformationGlyphs {
    val Category = storeLineVector("InfoCategory") {
        moveTo(4f, 4f); lineTo(10.5f, 4f); lineTo(10.5f, 10.5f); lineTo(4f, 10.5f); close()
        moveTo(13.5f, 4f); lineTo(20f, 4f); lineTo(20f, 10.5f); lineTo(13.5f, 10.5f); close()
        moveTo(4f, 13.5f); lineTo(10.5f, 13.5f); lineTo(10.5f, 20f); lineTo(4f, 20f); close()
        moveTo(13.5f, 13.5f); lineTo(20f, 13.5f); lineTo(20f, 20f); lineTo(13.5f, 20f); close()
    }
    val License = storeLineVector("License") {
        moveTo(6f, 3f); lineTo(18f, 3f); lineTo(20f, 8f); lineTo(12f, 13f); lineTo(4f, 8f); close()
    }
    val Website = storeLineVector("Website") {
        moveTo(12f, 3f); curveTo(16f, 3f, 19f, 6f, 19f, 12f); curveTo(19f, 18f, 16f, 21f, 12f, 21f)
        curveTo(8f, 21f, 5f, 18f, 5f, 12f); curveTo(5f, 6f, 8f, 3f, 12f, 3f); close()
    }
    val Version = storeLineVector("Version") {
        moveTo(12f, 4f); lineTo(20f, 12f); lineTo(12f, 20f); lineTo(4f, 12f); close()
    }
}

@Composable
fun ApplicationInformationCard(app: StoreApp, onOpenWebsite: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().shadedSurface()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text("App information", modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium, color = StoreColors.Text)
        InformationLine("Category", app.category.label, InformationGlyphs.Category)
        if (app.license.isNotBlank()) InformationLine("License", app.license, InformationGlyphs.License)
        // Versions in Demo Mode are simulated; never present them as upstream releases.
        app.version?.takeIf(String::isNotBlank)?.let { InformationLine("Version (demo)", it, InformationGlyphs.Version) }
        app.availableVersion?.takeIf(String::isNotBlank)?.let { InformationLine("Update available (demo)", it, InformationGlyphs.Version) }
        if (app.website.isNotBlank()) {
            val interactionSource = remember { MutableInteractionSource() }
            Column(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .motionPress(interactionSource)
                    .clickable(
                        interactionSource = interactionSource, indication = LocalIndication.current,
                        role = Role.Button, onClickLabel = "Open website", onClick = onOpenWebsite
                    )
                    .heightIn(min = 48.dp).padding(vertical = 4.dp),
                verticalArrangement = Arrangement.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(InformationGlyphs.Website, contentDescription = null, modifier = Modifier.size(16.dp),
                        tint = StoreColors.SecondaryText)
                    Text("Website", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                        color = StoreColors.SecondaryText)
                    Text(app.website, style = MaterialTheme.typography.bodyMedium, color = StoreColors.Primary,
                        textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun InformationLine(label: String, value: String, icon: ImageVector) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = StoreColors.SecondaryText)
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = StoreColors.SecondaryText)
        Text(value, style = MaterialTheme.typography.bodySmall, color = StoreColors.Text,
            textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun InstallButton(state: StoreState, progress: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val busy = state.isBusy
    val percent = progress.coerceIn(0, 100)
    val actualProgress = if (busy) percent / 100f else 0f
    val motion = LocalNexoraMotionEnabled.current
    val animatedProgress by animateFloatAsState(
        actualProgress,
        animationSpec = NexoraMotion.spec(NexoraMotion.Smooth),
        label = "App install progress"
    )
    val background by animateColorAsState(
        when (state) {
            StoreState.UpdateAvailable -> StoreColors.Primary.copy(alpha = 0.18f)
            StoreState.Failed -> StoreColors.Error.copy(alpha = 0.18f)
            else -> StoreColors.Primary
        },
        animationSpec = NexoraMotion.spec(NexoraMotion.Fast),
        label = "App action background"
    )
    val textColor = when (state) {
        StoreState.UpdateAvailable -> StoreColors.Primary
        StoreState.Failed -> StoreColors.Error
        else -> StoreColors.OnPrimary
    }
    val label = when (state) {
        StoreState.Available -> "Install"
        StoreState.Installed -> "Open"
        StoreState.UpdateAvailable -> "Open"
        StoreState.Failed -> "Retry"
        StoreState.Updating -> "Updating $percent%"
        else -> "Installing $percent%"
    }
    PrimaryButton(
        onClick = onClick,
        enabled = !busy,
        modifier = modifier.heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = background,
            contentColor = textColor,
            disabledContainerColor = StoreColors.Elevated,
            disabledContentColor = StoreColors.SecondaryText
        ),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (busy) {
                CircularProgressIndicator(
                    progress = { if (motion) animatedProgress.coerceIn(0f, actualProgress) else actualProgress },
                    modifier = Modifier.size(14.dp).clearAndSetSemantics {}, strokeWidth = 2.dp,
                    color = StoreColors.Primary, trackColor = StoreColors.Primary.copy(alpha = 0.18f),
                    strokeCap = StrokeCap.Round
                )
            } else if (state == StoreState.Available) {
                Icon(ComponentGlyphs.Download, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}

@Composable
fun ApplicationStatusIndicator(state: StoreState, modifier: Modifier = Modifier) {
    val color by animateColorAsState(
        when (state) {
            StoreState.Available -> StoreColors.SecondaryText
            StoreState.Installed -> StoreColors.Text
            StoreState.UpdateAvailable -> StoreColors.Warning
            StoreState.Failed -> StoreColors.Error
            else -> StoreColors.Primary
        },
        animationSpec = NexoraMotion.spec(NexoraMotion.Fast),
        label = "App status color"
    )
    val label = when (state) {
        StoreState.Available -> "Available"
        StoreState.Preparing -> "Preparing"
        StoreState.Downloading -> "Downloading"
        StoreState.Installing -> "Installing"
        StoreState.FinishingSetup -> "Finishing setup"
        StoreState.Installed -> "Installed"
        StoreState.UpdateAvailable -> "Update available"
        StoreState.Updating -> "Updating"
        StoreState.Failed -> "Failed"
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Text(label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@Composable
fun AppEmptyState(title: String, message: String, icon: String?, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ApplicationIcon(icon, title, size = 56.dp)
        Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
            color = StoreColors.Text, textAlign = TextAlign.Center)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = StoreColors.SecondaryText,
            textAlign = TextAlign.Center)
    }
}

@Composable
fun SectionHeading(
    text: String,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier.padding(horizontal = 16.dp)
) {
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text, modifier = Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleMedium, color = StoreColors.Text)
        if (action != null && onAction != null) {
            MotionTextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = StoreColors.Primary)) {
                Text(action, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

private val StoreState.isBusy: Boolean
    get() = when (this) {
        StoreState.Preparing, StoreState.Downloading, StoreState.Installing, StoreState.FinishingSetup,
        StoreState.Updating -> true
        else -> false
    }

private object ComponentGlyphs {
    val Download = storeLineVector("Download") {
        moveTo(12f, 3f); lineTo(12f, 15f)
        moveTo(7f, 10f); lineTo(12f, 15f); lineTo(17f, 10f)
        moveTo(5f, 18f); lineTo(5f, 21f); lineTo(19f, 21f); lineTo(19f, 18f)
    }
    val Overflow = storeLineVector("More options") {
        moveTo(12f, 5.9f); lineTo(12f, 6.1f)
        moveTo(12f, 11.9f); lineTo(12f, 12.1f)
        moveTo(12f, 17.9f); lineTo(12f, 18.1f)
    }
    val Chevron = storeLineVector("Chevron") {
        moveTo(9f, 5f); lineTo(16f, 12f); lineTo(9f, 19f)
    }
}
