package io.nexora.mock.widgets

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontFamily
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import io.nexora.mock.NexoraLinks
import io.nexora.mock.R
import io.nexora.mock.design.formatBytes
import java.text.NumberFormat

internal enum class WidgetLayout(
    val title: Int, val value: Int, val label: Int, val caption: Int,
    val horizontalPadding: Dp, val verticalPadding: Dp, val gap: Dp, val glyph: Dp
) {
    Compact(12, 17, 11, 9, 9.dp, 7.dp, 4.dp, 14.dp),
    Standard(15, 22, 12, 10, 12.dp, 9.dp, 6.dp, 17.dp),
    Expanded(20, 32, 15, 13, 18.dp, 15.dp, 10.dp, 24.dp)
}

internal fun widgetLayout(width: Dp, height: Dp): WidgetLayout = when {
    width >= 215.dp && height >= 184.dp -> WidgetLayout.Expanded
    width < 150.dp || height < 110.dp -> WidgetLayout.Compact
    else -> WidgetLayout.Standard
}

internal val LocalWidgetLayout = staticCompositionLocalOf { WidgetLayout.Standard }

@Composable
internal fun WidgetHeading(text: String, status: WidgetServerStatus, palette: WidgetPalette) {
    val size = LocalSize.current
    val typography = LocalWidgetLayout.current
    if (size.width < 185.dp && size.height >= 110.dp) {
        Column(GlanceModifier.fillMaxWidth()) {
            WidgetText(text, palette.text, size = typography.title, emphasized = true)
            WidgetBadge(status, palette)
        }
    } else {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            WidgetText(text, palette.text, GlanceModifier.defaultWeight(), size = typography.title, emphasized = true)
            Spacer(GlanceModifier.width(typography.gap))
            WidgetBadge(status, palette, concise = size.width < 160.dp)
        }
    }
}

@Composable
internal fun WidgetBadge(status: WidgetServerStatus, palette: WidgetPalette, concise: Boolean = false) {
    val resources = LocalContext.current.resources
    val statusId = when (status) {
        WidgetServerStatus.Online -> R.string.widget_online
        WidgetServerStatus.Offline -> R.string.widget_offline
        WidgetServerStatus.Reconnecting -> R.string.widget_reconnecting
        WidgetServerStatus.Shutdown -> R.string.widget_shutdown
        WidgetServerStatus.Unknown -> R.string.widget_unknown
        WidgetServerStatus.Stale -> R.string.widget_stale
    }
    val color = when (status) {
        WidgetServerStatus.Online, WidgetServerStatus.Offline,
        WidgetServerStatus.Reconnecting, WidgetServerStatus.Stale -> palette.accent
        WidgetServerStatus.Shutdown, WidgetServerStatus.Unknown -> palette.secondary
    }
    val label = when {
        status != WidgetServerStatus.Online ->
            resources.getString(R.string.widget_demo_status, resources.getString(statusId))
        concise -> resources.getString(R.string.widget_demo)
        else -> resources.getString(R.string.widget_demo_online_status, resources.getString(statusId))
    }
    WidgetText(label, color, size = LocalWidgetLayout.current.caption, emphasized = true)
}

@Composable
internal fun WidgetText(
    text: String,
    color: Color,
    modifier: GlanceModifier = GlanceModifier,
    size: Int = LocalWidgetLayout.current.label,
    emphasized: Boolean = false,
    maxLines: Int = 1
) {
    Text(
        text,
        modifier = modifier,
        maxLines = maxLines,
        style = TextStyle(
            color = ColorProvider(color),
            fontSize = size.sp,
            fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
            fontFamily = FontFamily.SansSerif
        )
    )
}

@Composable
internal fun WidgetIcon(id: Int, color: Color, size: Dp) {
    Image(ImageProvider(id), null, GlanceModifier.size(size), colorFilter = ColorFilter.tint(ColorProvider(color)))
}

@Composable
internal fun ServerStatusContent(snapshot: WidgetSnapshot, status: WidgetServerStatus, palette: WidgetPalette) {
    val resources = LocalContext.current.resources
    val typography = LocalWidgetLayout.current
    val height = LocalSize.current.height
    val uptime = snapshot.uptimeSeconds?.let(resources::duration) ?: resources.getString(R.string.widget_unavailable_compact)
    Column(GlanceModifier.fillMaxSize()) {
        WidgetText(snapshot.hostname, palette.text, size = typography.value, emphasized = true)
        WidgetBadge(status, palette)
        Spacer(GlanceModifier.defaultWeight())
        WidgetRule(palette)
        Spacer(GlanceModifier.height(typography.gap))
        if (height >= 132.dp) {
            WidgetText(resources.getString(R.string.widget_uptime), palette.secondary, size = typography.label)
            WidgetText(uptime, palette.text, size = if (height >= 184.dp) 25 else 16, emphasized = true)
        } else {
            WidgetText(resources.getString(R.string.widget_uptime_value, uptime), palette.text,
                size = typography.label, emphasized = true)
        }
        WidgetUpdateTime(snapshot, palette)
    }
}

@Composable
internal fun ResourceUsageContent(snapshot: WidgetSnapshot, config: WidgetConfig, palette: WidgetPalette) {
    val resources = LocalContext.current.resources
    val typography = LocalWidgetLayout.current
    val showCpu = WidgetMetric.Cpu in config.metrics
    val showRam = WidgetMetric.Ram in config.metrics
    if (!showCpu && !showRam) {
        NetworkUsageContent(snapshot, config, palette)
        return
    }
    Column(GlanceModifier.fillMaxSize()) {
        Row(GlanceModifier.defaultWeight().fillMaxWidth()) {
            if (showCpu) {
                MetricChart(
                    resources.getString(R.string.widget_cpu), resources.percentage(snapshot.cpuPercent),
                    snapshot.samples.map { it.cpuPercent }, 100.0, "cpu", palette.accent, palette,
                    GlanceModifier.defaultWeight().fillMaxHeight()
                )
            }
            if (showCpu && showRam) MetricDivider(palette)
            if (showRam) {
                MetricChart(
                    resources.getString(R.string.widget_ram), resources.percentage(snapshot.ramPercent),
                    snapshot.samples.map { it.ramPercent }, 100.0, "ram", palette.alternateSeries, palette,
                    GlanceModifier.defaultWeight().fillMaxHeight()
                )
            }
        }
        if (WidgetMetric.Network in config.metrics) {
            Spacer(GlanceModifier.height(typography.gap))
            WidgetRule(palette)
            Spacer(GlanceModifier.height(typography.gap))
            ResourceNetworkRow(snapshot, config, palette)
        }
    }
}

@Composable
private fun ResourceNetworkRow(snapshot: WidgetSnapshot, config: WidgetConfig, palette: WidgetPalette) {
    val context = LocalContext.current
    val resources = context.resources
    val typography = LocalWidgetLayout.current
    val nic = snapshot.widgetInterface(config)
    if (nic == null) {
        WidgetText(resources.getString(R.string.widget_interface_missing), palette.secondary)
        return
    }
    val link = actionStartActivity(NexoraLinks.intent(context, "network", config.interfaceId))
    Row(GlanceModifier.fillMaxWidth().clickable(link), verticalAlignment = Alignment.CenterVertically) {
        WidgetText(resources.getString(R.string.widget_receive_rate, resources.rate(nic.downBytesPerSecond)),
            palette.text, GlanceModifier.defaultWeight(), size = typography.label, emphasized = true)
        WidgetText(resources.getString(R.string.widget_send_rate, resources.rate(nic.upBytesPerSecond)),
            palette.text, GlanceModifier.defaultWeight(), size = typography.label, emphasized = true)
    }
}

@Composable
internal fun NetworkUsageContent(snapshot: WidgetSnapshot, config: WidgetConfig, palette: WidgetPalette) {
    val resources = LocalContext.current.resources
    val typography = LocalWidgetLayout.current
    val nic = snapshot.widgetInterface(config)
    if (nic == null) {
        WidgetText(resources.getString(R.string.widget_interface_missing), palette.secondary, maxLines = 2)
        WidgetUpdateTime(snapshot, palette)
        return
    }
    val down = snapshot.samples.map { it.network[nic.id]?.downBytesPerSecond?.toDouble() }
    val up = snapshot.samples.map { it.network[nic.id]?.upBytesPerSecond?.toDouble() }
    val maxRate = maxOf(down.filterNotNull().maxOrNull() ?: 0.0, up.filterNotNull().maxOrNull() ?: 0.0, 1.0)
    Column(GlanceModifier.fillMaxSize()) {
        WidgetText(nic.name, palette.accent, size = typography.caption, emphasized = true)
        Spacer(GlanceModifier.height(typography.gap))
        Row(GlanceModifier.defaultWeight().fillMaxWidth()) {
            MetricChart(resources.getString(R.string.widget_receive), resources.rate(nic.downBytesPerSecond),
                down, maxRate, null, palette.accent, palette, GlanceModifier.defaultWeight().fillMaxHeight())
            MetricDivider(palette)
            MetricChart(resources.getString(R.string.widget_send), resources.rate(nic.upBytesPerSecond),
                up, maxRate, null, palette.alternateSeries, palette, GlanceModifier.defaultWeight().fillMaxHeight())
        }
        Spacer(GlanceModifier.height(typography.gap))
        WidgetUpdateTime(snapshot, palette)
    }
}

internal fun WidgetSnapshot.widgetInterface(config: WidgetConfig): WidgetInterface? =
    if (config.interfaceId != null) interfaces.firstOrNull { it.id == config.interfaceId }
    else interfaces.firstOrNull { it.id == defaultInterfaceId } ?: interfaces.firstOrNull()

@Composable
internal fun StorageRaidContent(snapshot: WidgetSnapshot, config: WidgetConfig, palette: WidgetPalette) {
    val context = LocalContext.current
    val resources = context.resources
    val typography = LocalWidgetLayout.current
    val roomy = LocalSize.current.height >= 126.dp
    val count = if (LocalSize.current.height >= 164.dp) 3 else 2
    val rows = if (config.storageIds.isEmpty()) snapshot.storage else {
        val selected = snapshot.storage.filter { it.id in config.storageIds }
        selected + List((config.storageIds.size - selected.size).coerceAtLeast(0)) { null }
    }.take(count)
    if (rows.isEmpty()) {
        WidgetText(resources.getString(R.string.widget_unavailable), palette.secondary)
        return
    }
    Column(GlanceModifier.fillMaxSize()) {
        rows.forEachIndexed { index, storage ->
            if (index > 0) WidgetRule(palette)
            if (storage == null) {
                WidgetText(resources.getString(R.string.widget_storage_missing), palette.secondary,
                    GlanceModifier.defaultWeight(), size = typography.label)
            } else {
                val action = actionStartActivity(NexoraLinks.intent(context, "storage"))
                Column(GlanceModifier.defaultWeight().fillMaxWidth().clickable(action),
                    verticalAlignment = Alignment.CenterVertically) {
                    val color = palette.healthColor(storage.health)
                    val fraction = if (storage.usedBytes != null && storage.totalBytes != null && storage.totalBytes > 0)
                        (storage.usedBytes.toDouble() / storage.totalBytes).coerceIn(0.0, 1.0) else null
                    val condition = storage.rebuildPercent?.let {
                        resources.getString(R.string.widget_rebuild_progress, resources.percentage(it.toDouble()))
                    } ?: storage.statusLabel
                    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        WidgetText(storage.name, palette.text, GlanceModifier.defaultWeight(),
                            size = typography.label, emphasized = true)
                        Spacer(GlanceModifier.width(typography.gap))
                        val detail = if (roomy || storage.health == WidgetHealth.Healthy) {
                            resources.getString(R.string.widget_storage_usage,
                                resources.bytes(storage.usedBytes), resources.bytes(storage.totalBytes))
                        } else condition
                        WidgetText(detail, if (detail == condition) color else palette.secondary, size = typography.caption)
                    }
                    if (roomy) WidgetText(condition, color, size = typography.caption)
                    if (fraction != null) {
                        Spacer(GlanceModifier.height(if (roomy) 4.dp else 2.dp))
                        val barHeight = if (typography == WidgetLayout.Expanded) 9.dp else 5.dp
                        LinearProgressIndicator(fraction.toFloat(), GlanceModifier.fillMaxWidth().height(barHeight),
                            ColorProvider(if (storage.health == WidgetHealth.Healthy) palette.accent else color),
                            ColorProvider(palette.guide))
                    }
                }
            }
        }
    }
}

@Composable
internal fun SystemHealthContent(snapshot: WidgetSnapshot, palette: WidgetPalette) {
    val resources = LocalContext.current.resources
    val size = LocalSize.current
    val online = snapshot.status == WidgetServerStatus.Online
    val hasSpace = size.height >= 126.dp
    val entries = listOf(
        HealthEntry(R.string.widget_services, healthCount(online, snapshot.runningServices, snapshot.failedServices, hasSpace),
            healthTint(online, palette), "services", R.drawable.ic_services),
        HealthEntry(R.string.widget_storage, resources.getString(snapshot.storageHealth.label),
            palette.healthColor(snapshot.storageHealth), "storage", R.drawable.ic_storage),
        HealthEntry(R.string.widget_containers, healthCount(online, snapshot.runningContainers, snapshot.failedContainers, hasSpace),
            healthTint(online, palette), "podman", R.drawable.ic_apps_container)
    )
    if (size.height < 83.dp) {
        // Existing 4×1 instances retain their original dimensions after the provider changes to 2×2.
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            entries.forEach { entry -> HealthMetric(entry, palette, GlanceModifier.defaultWeight(), showIcon = false, twoLines = true) }
        }
    } else {
        Column(GlanceModifier.fillMaxSize()) {
            entries.forEachIndexed { index, entry ->
                if (index > 0) WidgetRule(palette)
                HealthMetric(entry, palette, GlanceModifier.defaultWeight().fillMaxWidth(),
                    showIcon = true, twoLines = hasSpace)
            }
        }
    }
}

private data class HealthEntry(val label: Int, val value: String, val color: Color, val destination: String, val icon: Int)

@Composable
private fun HealthMetric(
    entry: HealthEntry, palette: WidgetPalette, modifier: GlanceModifier, showIcon: Boolean, twoLines: Boolean
) {
    val context = LocalContext.current
    val typography = LocalWidgetLayout.current
    val title = context.getString(entry.label)
    val target = modifier.clickable(actionStartActivity(NexoraLinks.intent(context, entry.destination)))
    Row(target, verticalAlignment = Alignment.CenterVertically) {
        if (showIcon) {
            WidgetIcon(entry.icon, palette.accent, typography.glyph)
            Spacer(GlanceModifier.width(typography.gap))
        }
        if (twoLines) {
            Column(GlanceModifier.defaultWeight()) {
                WidgetText(title, palette.text, size = typography.label, emphasized = true)
                WidgetText(entry.value, entry.color, size = typography.caption)
            }
        } else {
            WidgetText(title, palette.text, GlanceModifier.defaultWeight(), size = typography.label, emphasized = true)
            WidgetText(entry.value, entry.color, size = typography.caption)
        }
    }
}

@Composable
private fun healthCount(available: Boolean, running: Int, failed: Int, roomy: Boolean): String {
    val resources = LocalContext.current.resources
    return when {
        !available -> resources.getString(R.string.widget_unavailable_compact)
        failed == 0 -> if (roomy) resources.getString(R.string.widget_running, running) else running.toString()
        roomy -> resources.getString(R.string.widget_health_counts, running, failed)
        else -> resources.getString(R.string.widget_health_counts_compact, running, failed)
    }
}

private fun healthTint(available: Boolean, palette: WidgetPalette) =
    if (available) palette.accent else palette.secondary

@Composable
private fun MetricChart(
    label: String, value: String, values: List<Double?>, ceiling: Double, destination: String?,
    accent: Color, palette: WidgetPalette, modifier: GlanceModifier
) {
    val context = LocalContext.current
    val typography = LocalWidgetLayout.current
    val target = destination?.let { modifier.clickable(actionStartActivity(NexoraLinks.intent(context, it))) } ?: modifier
    Column(target) {
        WidgetText(label, palette.secondary, size = typography.label, emphasized = true)
        val unitSeparator = value.lastIndexOf(' ')
        if (typography == WidgetLayout.Expanded && unitSeparator > 0) {
            WidgetText(value.substring(0, unitSeparator), palette.text, size = typography.value, emphasized = true)
            WidgetText(value.substring(unitSeparator + 1), palette.secondary, size = typography.caption)
        } else {
            val valueSize = if (value.length > 8) typography.value - 4 else typography.value
            WidgetText(value, palette.text, size = valueSize, emphasized = true)
        }
        Spacer(GlanceModifier.height(typography.gap))
        val chart = remember(values, ceiling, accent, palette, typography) {
            sparkline(values, ceiling, accent, palette, typography == WidgetLayout.Expanded)
        }
        if (chart != null) {
            Image(ImageProvider(chart), null, GlanceModifier.defaultWeight().fillMaxWidth(), ContentScale.FillBounds)
        } else {
            Spacer(GlanceModifier.defaultWeight())
        }
    }
}

@Composable
private fun MetricDivider(palette: WidgetPalette) {
    val spacing = LocalWidgetLayout.current.gap
    Spacer(GlanceModifier.width(spacing))
    Spacer(GlanceModifier.width(1.dp).fillMaxHeight().background(palette.guide.copy(alpha = .65f)))
    Spacer(GlanceModifier.width(spacing))
}

@Composable
private fun WidgetRule(palette: WidgetPalette) {
    Spacer(GlanceModifier.fillMaxWidth().height(1.dp).background(palette.guide.copy(alpha = .65f)))
}

@Composable
private fun WidgetUpdateTime(snapshot: WidgetSnapshot, palette: WidgetPalette) {
    val resources = LocalContext.current.resources
    val age = ((System.currentTimeMillis() - snapshot.updatedAtMillis) / 1000).coerceAtLeast(0)
    val label = if (age < 60) resources.getString(R.string.widget_updated_now)
        else resources.getString(R.string.widget_updated_ago, resources.duration(age))
    WidgetText(label, palette.secondary, size = LocalWidgetLayout.current.caption)
}

private fun sparkline(
    values: List<Double?>, ceiling: Double, color: Color, palette: WidgetPalette, expanded: Boolean
): Bitmap? {
    if (values.none { it != null && it.isFinite() }) return null
    val width = 192
    val height = if (expanded) 64 else 32
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val bottom = height - 2f
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = palette.guide.copy(alpha = .55f).toArgb() }
    (if (expanded) listOf(bottom * .33f, bottom * .66f, bottom) else listOf(bottom)).forEach { y ->
        canvas.drawLine(0f, y, width.toFloat(), y, paint)
    }
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color.toArgb()
        style = Paint.Style.STROKE
        strokeWidth = if (expanded) 2.3f else 1.8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, 0f, 0f, bottom, palette.chartFill.copy(alpha = .42f).toArgb(),
            palette.chartFill.copy(alpha = .04f).toArgb(), Shader.TileMode.CLAMP)
    }
    val line = Path()
    var firstX: Float? = null
    var lastX = 0f
    var lastY = 0f
    fun flush() {
        val start = firstX ?: return
        if (start == lastX) {
            canvas.drawPoint(lastX, lastY, stroke)
        } else {
            val area = Path(line).apply { lineTo(lastX, bottom); lineTo(start, bottom); close() }
            canvas.drawPath(area, fill)
            canvas.drawPath(line, stroke)
        }
        firstX = null
        line.reset()
    }
    values.forEachIndexed { index, value ->
        if (value == null || !value.isFinite()) {
            flush()
        } else {
            val x = 2f + index.toFloat() / values.lastIndex.coerceAtLeast(1) * (width - 4)
            val y = bottom - (value / ceiling).coerceIn(0.0, 1.0).toFloat() * (height - 5)
            if (firstX == null) {
                firstX = x
                line.moveTo(x, y)
            } else line.lineTo(x, y)
            lastX = x
            lastY = y
        }
    }
    flush()
    return bitmap
}

private val WidgetHealth.label: Int
    get() = when (this) {
        WidgetHealth.Healthy -> R.string.widget_healthy
        WidgetHealth.Warning -> R.string.widget_warning
        WidgetHealth.Critical -> R.string.widget_critical
        WidgetHealth.Unknown -> R.string.widget_unknown
    }

private fun WidgetPalette.healthColor(health: WidgetHealth): Color = when (health) {
    WidgetHealth.Healthy, WidgetHealth.Warning, WidgetHealth.Critical -> accent
    WidgetHealth.Unknown -> secondary
}

private fun Resources.duration(seconds: Long): String = when {
    seconds >= 86_400 -> getString(R.string.widget_uptime_days, seconds / 86_400, seconds / 3600 % 24, seconds / 60 % 60)
    seconds >= 3600 -> getString(R.string.widget_uptime_hours, seconds / 3600, seconds / 60 % 60)
    else -> getString(R.string.widget_uptime_minutes, seconds / 60)
}

private fun Resources.percentage(value: Double?): String = if (value == null || !value.isFinite()) {
    getString(R.string.widget_unavailable_compact)
} else {
    NumberFormat.getPercentInstance(configuration.locales[0]).apply { maximumFractionDigits = 1 }.format(value / 100)
}

private fun Resources.bytes(value: Long?): String =
    value?.let(::formatBytes) ?: getString(R.string.widget_unavailable_compact)

private fun Resources.rate(value: Long?): String =
    value?.let { getString(R.string.widget_rate, formatBytes(it)) } ?: getString(R.string.widget_unavailable_compact)
