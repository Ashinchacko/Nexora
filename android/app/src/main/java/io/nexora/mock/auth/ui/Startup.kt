package io.nexora.mock.auth.ui

import android.graphics.Paint
import android.graphics.PathMeasure
import android.graphics.RectF
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import io.nexora.mock.R
import io.nexora.mock.design.LocalNexoraMotionEnabled
import io.nexora.mock.design.NexoraMotion
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.first

private const val MoveStart = 2700
private const val SplashDuration = NexoraMotion.Splash
private val BrandWhite = Color(0xFFF5F5F5)
internal val SignInLogoTop = 18.dp
internal val SignInLogoSize = 76.dp
internal val SignInWordmarkWidth = 136.dp
internal val SignInWordmarkGap = 10.dp
internal val SignInWordmarkHeight = 25.dp

@Composable
internal fun StartupScreen(
    signedIn: Boolean,
    ready: Boolean,
    onComplete: () -> Unit,
    home: (@Composable () -> Unit)? = null,
    signIn: @Composable (showBrand: Boolean) -> Unit,
) {
    var elapsed by rememberSaveable { mutableIntStateOf(0) }
    val latestComplete by rememberUpdatedState(onComplete)
    val destinationKnown by rememberUpdatedState(ready)
    val motion = LocalNexoraMotionEnabled.current
    LaunchedEffect(motion) {
        val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        if (!motion || scale <= 0f) {
            elapsed = SplashDuration
        } else {
            var previousFrame = withFrameNanos { it }
            var elapsedNanos = elapsed * 1_000_000L
            while (elapsed < SplashDuration) {
                if (elapsed >= MoveStart && !destinationKnown) {
                    // Keep the completed brand visible while session restoration settles.
                    snapshotFlow { destinationKnown }.first { it }
                    previousFrame = withFrameNanos { it }
                }
                withFrameNanos { now ->
                    val limit = if (destinationKnown) SplashDuration else MoveStart
                    elapsedNanos = (elapsedNanos + ((now - previousFrame) / scale).toLong())
                        .coerceAtMost(limit * 1_000_000L)
                    elapsed = (elapsedNanos / 1_000_000L).toInt()
                    previousFrame = now
                }
            }
        }
    }
    val finished = ready && (elapsed >= SplashDuration || !motion)
    LaunchedEffect(finished) {
        if (finished) latestComplete()
    }
    if (!motion && ready) return
    val frame = if (motion) elapsed else SplashDuration

    val revealingSignIn = ready && !signedIn && frame >= MoveStart
    val fadingToHome = ready && signedIn && frame >= MoveStart
    val transition = phase(frame, MoveStart, SplashDuration)
    Box(Modifier.fillMaxSize()) {
        if (fadingToHome) home?.invoke()
        if (revealingSignIn) signIn(false)
        val splashFade = if (revealingSignIn || fadingToHome) 1f - transition else 1f
        BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent().changes.forEach { it.consume() }
            }
        }) {
            Box(
                Modifier.fillMaxSize().graphicsLayer { alpha = splashFade }.background(Color.Black),
            ) {
                AuthBackdrop(Modifier.fillMaxSize().alpha(phase(frame, 0, 700)), splash = true, light = phase(frame, 0, 1400))
            }
            val splashLogoSize = (maxWidth * .32f).coerceIn(76.dp, 144.dp)
            val splashLogoTop = (maxHeight * .46f - splashLogoSize / 2).coerceAtLeast(16.dp)
            val splashWordmarkWidth = (maxWidth * .47f).coerceIn(136.dp, 212.dp)
            val splashWordmarkGap = splashLogoSize * .14f
            val splashWordmarkHeight = splashWordmarkWidth * .18f
            val statusTop = with(LocalDensity.current) { WindowInsets.safeDrawing.getTop(this).toDp() }
            val brandMovement = if (revealingSignIn) transition else 0f
            val logoTop = lerp(splashLogoTop, statusTop + SignInLogoTop, brandMovement)
            val logoSize = lerp(splashLogoSize, SignInLogoSize, brandMovement)
            val wordmarkGap = lerp(splashWordmarkGap, SignInWordmarkGap, brandMovement)
            val wordmarkWidth = lerp(splashWordmarkWidth, SignInWordmarkWidth, brandMovement)
            val wordmarkHeight = lerp(splashWordmarkHeight, SignInWordmarkHeight, brandMovement)
            val logoReveal = phase(frame, 400, 1400)
            val brandFade = if (fadingToHome) splashFade else 1f
            NexoraBrandLogo(
                Modifier.align(Alignment.TopCenter).offset(y = logoTop).size(logoSize)
                    .graphicsLayer {
                        alpha = logoReveal * brandFade
                        scaleX = .92f + .08f * logoReveal
                        scaleY = scaleX
                    },
                highlight = .72f + .28f * logoReveal,
            )
            NexoraWordmark(
                modifier = Modifier.align(Alignment.TopCenter).offset(y = logoTop + logoSize + wordmarkGap)
                    .size(wordmarkWidth, wordmarkHeight).alpha(brandFade),
                reveal = ((frame - 1000) / 1300f).coerceIn(0f, 1f),
            )
        }
    }
}

private fun phase(elapsed: Int, start: Int, end: Int): Float =
    FastOutSlowInEasing.transform(((elapsed - start) / (end - start).toFloat()).coerceIn(0f, 1f))

@Composable
internal fun AuthBackdrop(modifier: Modifier = Modifier, splash: Boolean = false, light: Float = 1f) {
    Canvas(modifier) {
        val width = size.width
        val height = size.height
        val upperRadius = if (splash) width * .86f else width * .60f
        val lowerRadius = if (splash) width * .86f else width * .62f
        val upper = if (splash) Offset(-width * .23f, -height * .12f) else Offset(-width * .27f, -width * .43f)
        val lower = if (splash) Offset(width * 1.13f, height + width * .32f)
            else Offset(width * 1.23f, height + width * .43f)
        val upperEdge = upper + Offset(upperRadius * (.85f + .08f * light), upperRadius * .26f)
        val lowerEdge = lower - Offset(lowerRadius * (.52f - .06f * light), lowerRadius * .84f)
        drawCircle(
            Brush.radialGradient(listOf(Color(0xFF232323), Color(0xFF101010), Color(0xFF080808)),
                center = upperEdge, radius = upperRadius),
            upperRadius, upper,
        )
        drawCircle(
            Brush.radialGradient(listOf(Color(0xFF262626), Color(0xFF101010), Color(0xFF080808)),
                center = lowerEdge, radius = lowerRadius),
            lowerRadius, lower,
        )
        drawCircle(Color.White.copy(alpha = .04f), upperRadius, upper, style = Stroke(.7.dp.toPx()))
        drawCircle(Color.White.copy(alpha = .04f), lowerRadius, lower, style = Stroke(.7.dp.toPx()))
        if (splash) {
            val halo = Offset(width / 2, height * .46f)
            drawCircle(
                Brush.radialGradient(listOf(Color(0xFF171717), Color.Transparent), center = halo,
                    radius = width * .39f),
                radius = width * .39f, center = halo,
            )
        }
    }
}

private const val ServerOutline =
    "M14,12L34,12Q37,12 37,15L37,19Q37,22 34,22L14,22Q11,22 11,19L11,15Q11,12 14,12Z" +
    "M14,26L34,26Q37,26 37,29L37,33Q37,36 34,36L14,36Q11,36 11,33L11,29Q11,26 14,26Z"
private const val ServerIndicators = "M16,17L17,17M23,17L32,17M16,31L17,31M23,31L32,31"

@Composable
internal fun NexoraBrandLogo(modifier: Modifier = Modifier, highlight: Float = 1f) {
    val serverOutline = remember { PathParser().parsePathString(ServerOutline).toPath() }
    val indicators = remember { PathParser().parsePathString(ServerIndicators).toPath() }
    val stroke = remember { Stroke(width = 2f, cap = StrokeCap.Round) }
    Canvas(modifier) {
        val radius = CornerRadius(size.width * .22f)
        drawRoundRect(
            Brush.linearGradient(listOf(Color(0xFF303030), Color(0xFF161616), Color(0xFF111111))),
            cornerRadius = radius,
        )
        for ((center, intensity) in listOf(Offset.Zero to .44f, Offset(size.width, size.height) to .37f)) {
            drawRoundRect(
                Brush.radialGradient(
                    listOf(Color.White.copy(alpha = intensity * highlight), Color.Transparent),
                    center = center, radius = size.width * .53f,
                ),
                cornerRadius = radius,
            )
        }
        val inset = .65.dp.toPx()
        drawRoundRect(
            Brush.linearGradient(
                listOf(Color(0xFF969696), Color(0xFF545454), Color(0xFF2C2C2C), Color(0xFF878787)),
                end = Offset(size.width, size.height),
            ),
            topLeft = Offset(inset, inset),
            size = Size(size.width - 2 * inset, size.height - 2 * inset),
            cornerRadius = radius,
            style = Stroke(2 * inset),
        )
        val scale = size.width / 48
        withTransform({ scale(scale, scale, pivot = Offset.Zero) }) {
            drawPath(serverOutline, BrandWhite, style = stroke)
            drawPath(indicators, BrandWhite, alpha = highlight, style = stroke)
        }
    }
}

@Composable
internal fun NexoraWordmark(modifier: Modifier = Modifier, reveal: Float = 1f) {
    val resources = LocalContext.current.resources
    val wordmark = remember(resources) {
        val paint = Paint().apply {
            typeface = resources.getFont(R.font.nexora_matrix)
            textSize = 100f
        }
        val original = android.graphics.Path()
        paint.getTextPath("NEXORA", 0, 6, 0f, 0f, original)
        val bounds = RectF().also { original.computeBounds(it, true) }
        val measure = PathMeasure(original, true)
        val contours = buildList {
            do {
                val dot = android.graphics.Path()
                if (measure.getSegment(0f, measure.length, dot, true)) {
                    dot.close()
                    val dotBounds = RectF().also { dot.computeBounds(it, true) }
                    add(dotBounds.centerX() + .24f * dotBounds.centerY() to dot.asComposePath())
                }
            } while (measure.nextContour())
        }
        Wordmark(bounds, contours.sortedBy { it.first }.map { it.second })
    }
    Canvas(modifier.semantics { contentDescription = "Nexora" }) {
        val bounds = wordmark.bounds
        if (bounds.isEmpty) return@Canvas
        val scale = minOf(size.width / bounds.width(), size.height / bounds.height())
        withTransform({
            translate(
                left = (size.width - bounds.width() * scale) / 2 - bounds.left * scale,
                top = (size.height - bounds.height() * scale) / 2 - bounds.top * scale,
            )
            scale(scale, scale, pivot = Offset.Zero)
        }) {
            val revealWindow = .10f
            wordmark.dots.forEachIndexed { index, dot ->
                val start = (1f - revealWindow) * index / wordmark.dots.lastIndex.coerceAtLeast(1)
                val brightness = ((reveal - start) / revealWindow).coerceIn(0f, 1f)
                if (brightness > 0f) drawPath(dot, BrandWhite, alpha = brightness)
            }
        }
    }
}

private data class Wordmark(val bounds: RectF, val dots: List<Path>)
