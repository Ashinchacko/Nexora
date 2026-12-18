package io.nexora.mock.system
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import io.nexora.mock.*
import io.nexora.mock.R

import io.nexora.mock.design.*
@Composable
internal fun MountCard(mount: MountReading, modifier: Modifier = Modifier) {
    var details by rememberSaveable(mount.mountPath) { mutableStateOf(false) }
    val fraction = mount.usedFraction()
    val full = fraction != null && fraction >= 0.9f
    ShadedCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(if (full) R.drawable.ic_attention else R.drawable.ic_storage), null,
                    Modifier.size(22.dp), tint = if (full) attentionColor() else MaterialTheme.colorScheme.primary)
                Text(mount.mountPath, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f))
            }
            Text(if (mount.availableBytes != null) "${formatBytes(mount.availableBytes)} free" else "Free space unavailable",
                style = MaterialTheme.typography.titleMedium)
            if (fraction != null) {
                UsageBar(fraction, attention = full)
                MetricLabel("${(fraction * 100).roundToInt()}% used${if (full) " · Low space" else ""}")
            } else MetricLabel("Usage unavailable")
            MotionTextButton(onClick = { details = !details }) { Text(if (details) "Hide capacity" else "Capacity details") }
            AnimatedVisibility(
                visible = details,
                enter = expandVertically(expandFrom = Alignment.Top, animationSpec = NexoraMotion.spec()) +
                    fadeIn(NexoraMotion.spec()),
                exit = shrinkVertically(shrinkTowards = Alignment.Top, animationSpec = NexoraMotion.spec()) +
                    fadeOut(NexoraMotion.spec(NexoraMotion.Fast)),
            ) {
                Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    MetricLabel(mount.filesystemType)
                    MetricLabel(capacityLabel(mount.usedBytes, "used"))
                    MetricLabel(capacityLabel(mount.totalBytes, "total"))
                }
            }
        }
    }
}
