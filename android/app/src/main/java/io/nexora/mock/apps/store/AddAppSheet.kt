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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.motionPress
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.shadedSurface

/** Choices are UI navigation only; no real package or workload operation is performed here. */
enum class AddAppChoice { WebApp, LocalApp, Browse }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddAppSheet(onDismiss: () -> Unit, onChoose: (AddAppChoice) -> Unit) {
    NexoraBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Add app", style = MaterialTheme.typography.titleLarge,
                color = StoreColors.Text, modifier = Modifier.padding(bottom = 8.dp))
            AddChoiceRow("Add web app", "Save a website shortcut", AddSheetGlyphs.Web) { onChoose(AddAppChoice.WebApp) }
            AddChoiceRow("Add local app", "Choose a supported local file", AddSheetGlyphs.Local) { onChoose(AddAppChoice.LocalApp) }
            AddChoiceRow("Browse apps", "Explore Discover", AddSheetGlyphs.Browse) { onChoose(AddAppChoice.Browse) }
        }
    }
}

@Composable
private fun AddChoiceRow(title: String, subtitle: String, glyph: ImageVector, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier.fillMaxWidth().shadedSurface(RoundedCornerShape(12.dp), elevated = true)
            .motionPress(interactionSource)
            .clickable(
                interactionSource = interactionSource, indication = LocalIndication.current,
                role = Role.Button, onClick = onClick
            )
            .heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(glyph, contentDescription = null, tint = StoreColors.Primary, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = StoreColors.Text)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = StoreColors.SecondaryText)
        }
        Text("›", color = StoreColors.SecondaryText, style = MaterialTheme.typography.titleMedium)
    }
}

private object AddSheetGlyphs {
    val Web = storeLineVector("Web") {
        moveTo(12f, 3f); curveTo(17f, 3f, 21f, 7f, 21f, 12f)
        curveTo(21f, 17f, 17f, 21f, 12f, 21f); curveTo(7f, 21f, 3f, 17f, 3f, 12f)
        curveTo(3f, 7f, 7f, 3f, 12f, 3f); close()
        moveTo(3f, 12f); lineTo(21f, 12f)
    }
    val Local = storeLineVector("Local file") {
        moveTo(5f, 3f); lineTo(15f, 3f); lineTo(20f, 8f); lineTo(20f, 21f); lineTo(5f, 21f); close()
        moveTo(15f, 3f); lineTo(15f, 8f); lineTo(20f, 8f)
    }
    val Browse = storeLineVector("Browse") {
        moveTo(4f, 4f); lineTo(10f, 4f); lineTo(10f, 10f); lineTo(4f, 10f); close()
        moveTo(14f, 4f); lineTo(20f, 4f); lineTo(20f, 10f); lineTo(14f, 10f); close()
        moveTo(4f, 14f); lineTo(10f, 14f); lineTo(10f, 20f); lineTo(4f, 20f); close()
        moveTo(14f, 14f); lineTo(20f, 14f); lineTo(20f, 20f); lineTo(14f, 20f); close()
    }
}
