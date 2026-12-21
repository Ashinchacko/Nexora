package io.nexora.mock.design

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import kotlin.math.abs

internal val LocalDashboardMotionReady = staticCompositionLocalOf { true }

internal data class TelemetryPoint(
    val at: Instant,
    val value: Double?,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val gapBefore: Boolean = false,
    val sampleCount: Long? = null,
)
internal data class TelemetryLine(val name: String, val color: Color, val points: List<TelemetryPoint>)

/** Keep each null boundary plus bucket extrema: long windows stay cheap without drawing over outages. */
internal fun reduceForChart(points: List<TelemetryPoint>, budget: Int = 180): List<TelemetryPoint> {
    if (points.size <= budget * 2) return points
    val stride = (points.size + budget - 1) / budget
    return buildList {
        var i = 0
        while (i < points.size) {
            val start = i
            if (points[i].value == null) {
                while (i < points.size && points[i].value == null) i++
                add(points[start]); if (i > start + 1) add(points[i - 1])
            } else {
                var low = i; var high = i
                while (i < points.size && i - start < stride) {
                    val value = points[i].value ?: break
                    if ((points[i].minimum ?: value) < (points[low].minimum ?: points[low].value!!)) low = i
                    if ((points[i].maximum ?: value) > (points[high].maximum ?: points[high].value!!)) high = i
                    i++
                }
                listOf(start, low, high, i - 1).distinct().sorted().forEach { add(points[it]) }
            }
        }
    }
}

internal fun normalizeTelemetry(
    points: List<TelemetryPoint>,
    window: ClosedRange<Instant>?,
    maximumGapMs: Long?,
): List<TelemetryPoint> {
    val ordered = points.asSequence()
        .filter { window == null || it.at in window }
        .associateBy { it.at }
        .values.sortedBy { it.at }
    return buildList {
        ordered.forEachIndexed { index, point ->
            val previous = ordered.getOrNull(index - 1)
            if (previous?.value != null && point.value != null) {
                val gap = point.at.toEpochMilli() - previous.at.toEpochMilli()
                if (gap > 1 && (point.gapBefore || (maximumGapMs != null && gap > maximumGapMs))) {
                    add(TelemetryPoint(previous.at.plusMillis(gap / 2), null))
                }
            }
            add(point)
        }
    }
}

internal fun telemetryFraction(at: Instant, begin: Instant, end: Instant): Float {
    val span = end.toEpochMilli() - begin.toEpochMilli()
    if (span <= 0) return 0.5f
    return ((at.toEpochMilli() - begin.toEpochMilli()).toDouble() / span).coerceIn(0.0, 1.0).toFloat()
}

internal fun nearestAt(points: List<TelemetryPoint>, epoch: Long): Int =
    nearestAtMillis(points, epoch * 1_000L)

internal fun nearestAtMillis(points: List<TelemetryPoint>, epoch: Long): Int {
    if (points.isEmpty()) return -1
    val index = points.binarySearchBy(epoch) { it.at.toEpochMilli() }
    if (index >= 0) return index
    val right = (-index - 1).coerceIn(points.indices)
    val left = (right - 1).coerceAtLeast(0)
    return if (abs(points[left].at.toEpochMilli() - epoch) <= abs(points[right].at.toEpochMilli() - epoch)) left else right
}

/** Timestamp-proportional paths; isolated samples stay visible and absent samples leave a gap. */
@Composable
internal fun TelemetryChart(
    lines: List<TelemetryLine>, min: Double, max: Double, description: String, modifier: Modifier = Modifier,
    grid: Boolean = false, selected: Instant? = null, onInspect: ((Instant) -> Unit)? = null,
    windowKey: Any? = null, timeWindow: ClosedRange<Instant>? = null, animateSamples: Boolean = true,
    maximumGapMs: Long? = null,
) {
    val normalized = remember(lines, timeWindow, maximumGapMs) {
        lines.map { it.copy(points = normalizeTelemetry(it.points, timeWindow, maximumGapMs)) }
    }
    val timeline = remember(normalized) {
        normalized.flatMap { line -> line.points.filter { it.value != null } }.distinctBy { it.at }.sortedBy { it.at }
    }
    val begin = timeWindow?.start ?: timeline.firstOrNull()?.at ?: Instant.EPOCH
    val finish = timeWindow?.endInclusive ?: timeline.lastOrNull()?.at ?: begin
    val end = timeline.lastOrNull()?.at?.toEpochMilli() ?: begin.toEpochMilli()
    val span = finish.toEpochMilli() - begin.toEpochMilli()
    val previousEpoch = timeline.getOrNull(timeline.lastIndex - 1)?.at?.toEpochMilli()
    val displayed = remember(normalized) { normalized.map { it.copy(points = reduceForChart(it.points)) } }
    val motion = LocalNexoraMotionEnabled.current
    val motionReady = LocalDashboardMotionReady.current
    var presentedWindow by rememberSaveable { mutableStateOf(false) }
    val entrance = remember { Animatable(if (motion && !presentedWindow) 0f else 1f) }
    val freshness = remember { Animatable(0f) }
    var previousWindow by remember { mutableStateOf(windowKey) }
    LaunchedEffect(windowKey, motion, motionReady) {
        if (motion && !motionReady) return@LaunchedEffect
        if (motion && (!presentedWindow || previousWindow != windowKey)) {
            entrance.snapTo(if (presentedWindow) .62f else 0f)
            entrance.animateTo(1f, NexoraMotion.spec(NexoraMotion.Smooth))
        } else {
            entrance.snapTo(1f)
        }
        previousWindow = windowKey
        presentedWindow = true
    }
    var previousEnd by remember(windowKey) { mutableStateOf(end) }
    if (animateSamples) LaunchedEffect(end, motion, motionReady, windowKey) {
        val added = end > previousEnd
        previousEnd = end
        if (motion && motionReady && added) {
            freshness.snapTo(1f)
            freshness.animateTo(0f, NexoraMotion.spec(NexoraMotion.Smooth))
        } else {
            freshness.snapTo(0f)
        }
    }
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .56f)
    val marker = MaterialTheme.colorScheme.onSurface
    val insetPx = with(LocalDensity.current) { 2.dp.toPx() }
    val inspect by rememberUpdatedState<(Float, Int) -> Unit> { x, width ->
        val plotRatio = ((x - insetPx) / (width - insetPx * 2).coerceAtLeast(1f)).coerceIn(0f, 1f)
        val at = begin.toEpochMilli() + (plotRatio * span).toLong()
        timeline.getOrNull(nearestAtMillis(timeline, at))?.let { onInspect?.invoke(it.at) }
    }
    val gestures = if (onInspect == null) Modifier else Modifier
        .pointerInput(Unit) { detectTapGestures { inspect(it.x, size.width) } }
        .pointerInput(Unit) { detectHorizontalDragGestures(onDragStart = { inspect(it.x, size.width) }) { change, _ ->
            change.consume()
            inspect(change.position.x, size.width)
        } }
    val inspection = rememberUpdatedState(selected)
    val plot = remember(displayed, normalized, begin, finish, end, previousEpoch, min, max, grid, gridColor, marker, motion) {
        Modifier.drawWithCache {
            val inset = 2.dp.toPx()
            val plotWidth = (size.width - inset * 2).coerceAtLeast(0f)
            val plotHeight = (size.height - inset * 2).coerceAtLeast(0f)
            val valueSpan = (max - min).coerceAtLeast(.000001)
            fun x(at: Instant) = inset + plotWidth * telemetryFraction(at, begin, finish)
            fun y(value: Double) = inset + plotHeight * (1f - ((value - min) / valueSpan).coerceIn(0.0, 1.0).toFloat())
            val series = displayed.mapIndexed { index, line ->
                val dash = if (index % 2 == 1) PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())) else null
                val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dash)
                val accent = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dash)
                val fill = Path()
                val path = Path()
                val dots = mutableListOf<Offset>()
                val extrema = mutableListOf<Pair<Offset, Offset>>()
                var count = 0
                var first = Offset.Zero
                var last = Offset.Zero
                fun finishRun() {
                    if (count > 1) {
                        fill.lineTo(last.x, y(min))
                        fill.lineTo(first.x, y(min))
                        fill.close()
                    } else if (count == 1) {
                        dots += last
                    }
                    count = 0
                }
                line.points.forEach { point ->
                    val value = point.value
                    if (value == null) {
                        finishRun()
                    } else {
                        last = Offset(x(point.at), y(value))
                        val minimum = point.minimum
                        val maximum = point.maximum
                        if (minimum != null && maximum != null && minimum < maximum) {
                            extrema += Offset(last.x, y(maximum)) to Offset(last.x, y(minimum))
                        }
                        when (count++) {
                            0 -> first = last
                            1 -> {
                                path.moveTo(first.x, first.y)
                                path.lineTo(last.x, last.y)
                                fill.moveTo(first.x, first.y)
                                fill.lineTo(last.x, last.y)
                            }
                            else -> {
                                path.lineTo(last.x, last.y)
                                fill.lineTo(last.x, last.y)
                            }
                        }
                    }
                }
                finishRun()
                val latestPoint = line.points.lastOrNull()?.takeIf { it.at.toEpochMilli() == end }
                val priorPoint = line.points.getOrNull(line.points.lastIndex - 1)
                    ?.takeIf { it.at.toEpochMilli() == previousEpoch }
                val latest = latestPoint?.let { point -> point.value?.let { Offset(x(point.at), y(it)) } }
                val prior = priorPoint?.let { point -> point.value?.let { Offset(x(point.at), y(it)) } }
                val latestPath = if (latest != null && prior != null) Path().apply {
                    moveTo(prior.x, prior.y)
                    lineTo(latest.x, latest.y)
                } else null
                SeriesGeometry(line.color, path, fill, dots, extrema, stroke, accent, latest, latestPath,
                    Brush.verticalGradient(listOf(line.color.copy(alpha = .23f), Color.Transparent)))
            }
            val dotRadius = 2.dp.toPx()
            val markerLine = marker.copy(alpha = .7f)
            onDrawBehind {
                if (grid) for (i in 0..4) {
                    val gy = inset + plotHeight * i / 4f
                    val gx = inset + plotWidth * i / 4f
                    drawLine(gridColor, Offset(inset, gy), Offset(inset + plotWidth, gy), 1f)
                    drawLine(gridColor, Offset(gx, inset), Offset(gx, inset + plotHeight), 1f)
                }
                val opacity = if (motion) entrance.value else 1f
                val glow = if (motion) .42f * freshness.value * opacity else 0f
                series.forEach { geometry ->
                    drawPath(geometry.fill, geometry.brush, alpha = opacity)
                    if (glow > 0f) {
                        if (geometry.latestPath != null) {
                            drawPath(geometry.latestPath, geometry.color, alpha = glow, style = geometry.accent)
                        } else if (geometry.latest != null) {
                            drawCircle(geometry.color, dotRadius * 1.5f, geometry.latest, alpha = glow)
                        }
                    }
                    geometry.extrema.forEach { (top, bottom) ->
                        drawLine(geometry.color, top, bottom, strokeWidth = 1.dp.toPx(), alpha = .45f * opacity)
                    }
                    drawPath(geometry.path, geometry.color, alpha = opacity, style = geometry.stroke)
                    geometry.dots.forEach { dot -> drawCircle(geometry.color, dotRadius, dot, alpha = opacity) }
                }
                inspection.value?.takeIf { it in begin..finish }?.let { time ->
                    val px = x(time)
                    drawLine(markerLine, Offset(px, 0f), Offset(px, size.height), 1.dp.toPx())
                    normalized.forEach { line ->
                        line.points.getOrNull(nearestAtMillis(line.points, time.toEpochMilli()))
                            ?.takeIf { it.at == time }?.value?.let { value ->
                            val position = Offset(px, y(value))
                            drawCircle(marker, 4.dp.toPx(), position)
                            drawCircle(line.color, 2.5.dp.toPx(), position)
                        }
                    }
                }
            }
        }
    }
    Spacer(modifier.then(gestures).semantics { contentDescription = description }.then(plot))
}

private data class SeriesGeometry(
    val color: Color,
    val path: Path,
    val fill: Path,
    val dots: List<Offset>,
    val extrema: List<Pair<Offset, Offset>>,
    val stroke: Stroke,
    val accent: Stroke,
    val latest: Offset?,
    val latestPath: Path?,
    val brush: Brush,
)
