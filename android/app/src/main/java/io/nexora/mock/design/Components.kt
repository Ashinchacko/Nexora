package io.nexora.mock.design
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.util.Locale
import io.nexora.mock.*

@Composable
internal fun SummaryRow(icon: Int, title: String, detail: String, attention: Boolean = false, critical: Boolean = false) {
    ShadedCard(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(painterResource(icon), null, Modifier.size(22.dp),
                tint = if (attention) attentionColor(critical) else MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(detail, style = MaterialTheme.typography.bodyMedium,
                    color = if (attention) attentionColor(critical) else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun CpuCard(value: Double?, modifier: Modifier) {
    MetricCard(modifier) {
        MetricLabel("CPU")
        Text(value?.let { "${formatNumber(it)}%" } ?: "Unavailable",
            style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        value?.let { UsageBar((it / 100.0).toFloat()) }
        MetricLabel("Utilization")
    }
}

@Composable
internal fun MemoryCard(snapshot: Snapshot, modifier: Modifier) {
    val used = snapshot.memoryUsedBytes
    val available = snapshot.memoryAvailableBytes
    val total = if (used != null && available != null) used.toDouble() + available.toDouble() else null
    val fraction = if (total != null && total > 0 && used != null) (used / total).toFloat() else null
    MetricCard(modifier) {
        MetricLabel("RAM")
        Text(fraction?.let { "${formatNumber(it * 100.0)}%" } ?: "Unavailable",
            style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        fraction?.let { UsageBar(it) }
        MetricLabel("${formatBytes(used)} used")
        if (fraction == null) MetricLabel(capacityLabel(available, "available"))
    }
}
@Composable
internal fun MetricCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    ShadedCard(
        modifier = modifier.semantics(mergeDescendants = true) {},
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun SectionTitle(text: String) = Text(
    text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
)

@Composable
internal fun MetricLabel(text: String) = Text(
    text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
internal fun <T> MotionValue(
    value: T,
    modifier: Modifier = Modifier,
    duration: Int = NexoraMotion.Fast,
    animate: Boolean = true,
    enter: Boolean = false,
    content: @Composable (T) -> Unit,
) {
    if (!animate || !LocalNexoraMotionEnabled.current) {
        Box(modifier) { content(value) }
    } else {
        val entrance = if (enter) {
            val opacity = remember { Animatable(.65f) }
            val motionReady = LocalDashboardMotionReady.current
            LaunchedEffect(motionReady) {
                if (motionReady) opacity.animateTo(1f, NexoraMotion.spec(NexoraMotion.Standard))
            }
            Modifier.graphicsLayer { alpha = opacity.value }
        } else Modifier
        Crossfade(value, modifier.then(entrance), animationSpec = NexoraMotion.spec(duration), label = "Reading") { displayed ->
            val visibility = if (displayed == value) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() }
            Box(visibility) { content(displayed) }
        }
    }
}

@Composable
internal fun UsageBar(fraction: Float, attention: Boolean = false) {
    val color = if (attention) attentionColor() else MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.outlineVariant
    val target = fraction.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f
    val motion = LocalNexoraMotionEnabled.current
    val progress = animateFloatAsState(target, NexoraMotion.spec(NexoraMotion.Smooth), label = "Usage")
    Canvas(Modifier.fillMaxWidth().height(8.dp).clearAndSetSemantics {}) {
        val corner = CornerRadius(size.height / 2)
        drawRoundRect(track, cornerRadius = corner)
        val shown = if (motion) progress.value.coerceIn(0f, target) else target
        if (shown > 0f) drawRoundRect(color, size = Size(size.width * shown, size.height), cornerRadius = corner)
    }
}

internal fun capacityLabel(value: Long?, label: String): String = if (value == null) {
    "${label.replaceFirstChar { it.titlecase(Locale.getDefault()) }}: Unavailable"
} else "${formatBytes(value)} $label"

internal fun formatBytes(bytes: Long?): String {
    if (bytes == null) return "Unavailable"
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return "${formatNumber(value)} ${units[unit]}"
}

internal fun formatNumber(value: Double): String = NumberFormat.getNumberInstance().apply {
    maximumFractionDigits = 1
}.format(value)
