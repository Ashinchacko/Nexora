package io.nexora.mock.home

import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.nexora.mock.StorageDevice
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import io.nexora.mock.raid.ui.storageBytes
import io.nexora.mock.raid.ui.storageHealthLabel
import io.nexora.mock.raid.ui.storageTypeLabel

/** Known filesystem bytes are separate from capacity outside partitions. */
internal data class Space(val id: String, val name: String, val detail: String, val total: Long,
                          val used: Long?, val available: Long?, val unallocated: Long,
                          val usedComplete: Boolean, val availableComplete: Boolean) {
    val unmeasured get() = (total - (used ?: 0L) - (available ?: 0L) - unallocated).coerceAtLeast(0L)
}
internal fun storageSpaces(state: DemoState): List<Space> = state.drives.map { drive ->
    val partitions = state.partitions.filter { it.driveId == drive.id }
    val systems = state.filesystems.filter { fs -> partitions.any { it.id == fs.partitionId } }
    val coverage = partitions.all { p -> systems.count { it.partitionId == p.id } == 1 }
    Space(drive.id, drive.model, "/dev/${drive.id} · ${drive.kind}", drive.capacityBytes,
        systems.mapNotNull { it.usedBytes }.takeIf { it.isNotEmpty() }?.sum(),
        systems.mapNotNull { it.availableBytes }.takeIf { it.isNotEmpty() }?.sum(),
        (drive.capacityBytes - partitions.sumOf { it.sizeBytes }).coerceAtLeast(0L),
        coverage && systems.all { it.usedBytes != null }, coverage && systems.all { it.availableBytes != null })
}
internal fun liveStorageSpace(device: StorageDevice): Space {
    val filesystemCapacity = device.filesystemTotalBytes?.takeIf { it > 0 }
    val used = device.usedBytes?.takeIf { filesystemCapacity != null }
    val available = device.availableBytes?.takeIf { filesystemCapacity != null }
    val detail = listOf(
        device.path.ifBlank { device.device },
        storageTypeLabel(device),
        storageHealthLabel(device.health),
        storageBytes(device.capacityBytes),
    ).filter(String::isNotBlank).joinToString(" · ")
    return Space(device.id, device.name, detail, filesystemCapacity ?: 0L, used, available,
        0L, used != null, available != null)
}
/** Resolve old persisted filesystem selections to their physical drive, or a safe first drive. */
internal fun selectedStorageSpace(state: DemoState, spaces: List<Space>, id: String): Space? {
    val driveId = state.filesystems.find { it.id == id }?.partitionId?.let { partition -> state.partitions.find { it.id == partition }?.driveId }
    return spaces.find { it.id == id } ?: spaces.find { it.id == driveId } ?: spaces.firstOrNull()
}
private data class StorageFractions(val used: Float, val available: Float, val unallocated: Float)

@Composable internal fun SpaceDonut(space: Space, modifier: Modifier) {
    val total = space.total.coerceAtLeast(1).toDouble()
    val target = StorageFractions(
        ((space.used ?: 0L) / total).toFloat().coerceIn(0f, 1f),
        ((space.available ?: 0L) / total).toFloat().coerceIn(0f, 1f),
        (space.unallocated / total).toFloat().coerceIn(0f, 1f),
    )
    val motion = LocalNexoraMotionEnabled.current
    val transition = updateTransition(target, label = "Storage allocation")
    val used by transition.animateFloat({ NexoraMotion.spec(400) }, label = "Used") { it.used }
    val available by transition.animateFloat({ NexoraMotion.spec(400) }, label = "Available") { it.available }
    val unallocated by transition.animateFloat({ NexoraMotion.spec(400) }, label = "Unallocated") { it.unallocated }
    val scheme = MaterialTheme.colorScheme
    val description = if (space.total == 0L) "${space.name}: utilization unavailable" else "${space.name}: ${if (space.usedComplete) "Used" else "Known used"} ${formatBytes(space.used)}, ${if (space.availableComplete) "available" else "known available"} ${formatBytes(space.available)}, unallocated ${formatBytes(space.unallocated)}"
    Canvas(modifier.semantics { contentDescription = description }) {
        val width = size.minDimension * .145f
        val stroke = Stroke(width)
        val inset = Offset(width / 2, width / 2)
        val arcSize = Size(size.width - width, size.height - width)
        drawArc(scheme.outlineVariant, -90f, 360f, false, inset, arcSize, style = stroke)
        var start = -90f
        fun segment(color: androidx.compose.ui.graphics.Color, fraction: Float) {
            val sweep = (fraction * 360f).coerceIn(0f, (270f - start).coerceAtLeast(0f))
            if (sweep > 0) drawArc(color, start, sweep, false, inset, arcSize, style = stroke)
            start += sweep
        }
        segment(scheme.primary, if (motion) used else target.used)
        segment(scheme.surfaceVariant, if (motion) available else target.available)
        segment(scheme.tertiary, if (motion) unallocated else target.unallocated)
    }
}
@Composable internal fun StorageSelector(spaces: List<Space>, selected: Space, onSelection: (String) -> Unit, modifier: Modifier = Modifier) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier) {
        MotionOutlinedButton(onClick = { menu = true }, contentPadding = PaddingValues(horizontal = 7.dp)) {
            MotionValue(selected.name, duration = NexoraMotion.Smooth) { name ->
                Text("$name ▾", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            spaces.forEach { item -> DropdownMenuItem(text = { Column { Text(item.name); MetricLabel(item.detail) } }, onClick = { menu = false; onSelection(item.id) }) }
        }
    }
}
