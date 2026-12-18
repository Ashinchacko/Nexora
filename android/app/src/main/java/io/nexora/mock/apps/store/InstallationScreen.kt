package io.nexora.mock.apps.store

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.StoreStage
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.PrimaryButton

@Composable
fun InstallationScreen(app: StoreApp, onBack: () -> Unit, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val complete = app.state == StoreState.Installed
    val updating = app.state == StoreState.Updating
    Column(modifier = modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MotionTextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("‹ Back") }
        }
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ApplicationIcon(app.iconKey, app.name, size = 72.dp)
            val title = when {
                complete -> "${app.name} is ready"
                updating -> "Updating ${app.name}"
                else -> "Installing ${app.name}"
            }
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
                color = StoreColors.Text, modifier = Modifier.semantics { heading() })
            MotionDestination(app.stage, direction = 0, duration = NexoraMotion.Fast) {
                Text(stageMessage(app.stage, complete), style = MaterialTheme.typography.bodyMedium,
                    color = StoreColors.SecondaryText, textAlign = TextAlign.Center)
            }
            InstallationProgress(app.state, app.progress, app.stage, Modifier.fillMaxWidth())
        }
        if (complete) {
            PrimaryButton(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Done") }
        } else {
            MotionOutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                border = BorderStroke(1.dp, StoreColors.Primary.copy(alpha = 0.45f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = StoreColors.Primary)) { Text("Cancel") }
        }
    }
}

private fun stageMessage(stage: StoreStage?, complete: Boolean): String = when {
    complete -> "Installation complete"
    stage == StoreStage.Preparing -> "Preparing download…"
    stage == StoreStage.Downloading -> "Downloading application files…"
    stage == StoreStage.Installing -> "Setting up the application…"
    stage == StoreStage.FinishingSetup -> "Finishing setup…"
    else -> "Preparing download…"
}
