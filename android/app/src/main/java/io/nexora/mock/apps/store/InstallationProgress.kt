package io.nexora.mock.apps.store

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.StoreStage
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.design.LocalNexoraMotionEnabled
import io.nexora.mock.design.MotionProgress
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.shadedSurface

@Composable
fun InstallationProgress(state: StoreState, progress: Int, stage: StoreStage?, modifier: Modifier) {
    val percent = progress.coerceIn(0, 100)
    Column(
        modifier = modifier.fillMaxWidth().shadedSurface()
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        MotionProgress(percent / 100f, Modifier.fillMaxWidth().height(8.dp),
            color = StoreColors.Primary, trackColor = StoreColors.Elevated)
        Text("$percent%", style = MaterialTheme.typography.labelLarge, color = StoreColors.Primary,
            modifier = Modifier.semantics { contentDescription = "$percent percent complete" })
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            StoreStage.activeOrder.forEach { item ->
                val active = item == stage && state != StoreState.Installed
                val reached = state == StoreState.Installed || (stage != null && item.ordinal < stage.ordinal)
                InstallationStageItem(item, reached = reached, active = active, modifier = Modifier)
            }
        }
    }
}

@Composable
fun InstallationStageItem(stage: StoreStage, reached: Boolean, active: Boolean, modifier: Modifier) {
    val indicator = if (reached || active) StoreColors.Primary else StoreColors.SecondaryText
    val motion = LocalNexoraMotionEnabled.current
    val color by animateColorAsState(indicator, NexoraMotion.spec(NexoraMotion.Fast), label = "Install stage")
    val checkScale by animateFloatAsState(
        targetValue = if (reached) 1f else 0f,
        animationSpec = NexoraMotion.spec(NexoraMotion.Fast), label = "Install stage check"
    )
    val checkColor = StoreColors.OnPrimary
    Row(modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
        .semantics { contentDescription = "${stageLabel(stage)}, ${if (reached) "complete" else if (active) "in progress" else "pending"}" },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Canvas(Modifier.size(24.dp)) {
            drawCircle(
                color = if (motion) color else indicator,
                radius = 9.dp.toPx(),
                style = if (reached || active) Fill else Stroke(2.dp.toPx())
            )
            if (reached) {
                val check = Path().apply {
                    moveTo(6.dp.toPx(), 12.dp.toPx())
                    lineTo(10.dp.toPx(), 16.dp.toPx())
                    lineTo(18.dp.toPx(), 8.dp.toPx())
                }
                val amount = if (motion) checkScale else 1f
                scale(amount) {
                    drawPath(check, checkColor, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
                }
            }
        }
        Text(stageLabel(stage), color = if (reached || active) StoreColors.Text else StoreColors.SecondaryText,
            style = MaterialTheme.typography.bodyMedium)
    }
}

private fun stageLabel(stage: StoreStage) = when(stage) {
    StoreStage.Preparing -> "Preparing"
    StoreStage.Downloading -> "Downloading"
    StoreStage.Installing -> "Installing"
    StoreStage.FinishingSetup -> "Finishing setup"
    StoreStage.Installed -> "Installed"
}
