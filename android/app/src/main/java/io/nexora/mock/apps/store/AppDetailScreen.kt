package io.nexora.mock.apps.store

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionOutlinedButton

@Composable
fun AppDetailScreen(
    app: StoreApp,
    onBack: () -> Unit,
    onInstall: () -> Unit,
    onOpen: () -> Unit,
    onManage: () -> Unit,
    onWishlist: () -> Unit,
    onOpenWebsite: () -> Unit,
    modifier: Modifier = Modifier
) {
    val installed = when (app.state) {
        StoreState.Installed, StoreState.UpdateAvailable, StoreState.Updating -> true
        else -> false
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            MotionIconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                val mirror = LocalLayoutDirection.current == LayoutDirection.Rtl
                Icon(
                    imageVector = detailBackArrow,
                    contentDescription = "Back",
                    modifier = Modifier.size(24.dp).scale(if (mirror) -1f else 1f, 1f),
                    tint = StoreColors.Text
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column {
                ApplicationIdentityHeader(app)
                if (installed) {
                    ApplicationStatusIndicator(
                        state = if (app.state == StoreState.UpdateAvailable) StoreState.UpdateAvailable else StoreState.Installed,
                        modifier = Modifier.padding(start = 104.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                AppDescription(if (app.catalogId == "immich") immichDescription else app.summary, app.description)
                ApplicationInformationCard(app, onOpenWebsite = onOpenWebsite)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    InstallButton(
                        state = app.state,
                        progress = app.progress,
                        onClick = if (app.state == StoreState.Installed || app.state == StoreState.UpdateAvailable) onOpen else onInstall,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (installed || app.installedId != null) {
                        DetailSecondaryButton("Manage", onManage)
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailSecondaryButton(label: String, onClick: () -> Unit) {
    MotionOutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, StoreColors.Primary.copy(alpha = 0.45f)),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = StoreColors.Primary)
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

private val detailBackArrow = storeLineVector("Back") {
    moveTo(20f, 12f); lineTo(4f, 12f)
    moveTo(12f, 4f); lineTo(4f, 12f); lineTo(12f, 20f)
}
