package io.nexora.mock.design

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

internal object NexoraMotion {
    const val Instant = 90
    const val Fast = 150
    const val Standard = 250
    const val Smooth = 350
    const val Extended = 450
    const val Splash = 3200

    fun <T> spec(duration: Int = Standard) = tween<T>(duration, easing = FastOutSlowInEasing)
    fun <T> enter(duration: Int = Standard) = tween<T>(duration, easing = LinearOutSlowInEasing)
    val placement = spring<IntOffset>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
}

internal val LocalNexoraMotionEnabled = staticCompositionLocalOf { true }
private data class MotionPreferences(val haptics: Boolean, val updateHaptics: (Boolean) -> Unit)
private val LocalMotionPreferences = staticCompositionLocalOf { MotionPreferences(true) {} }

@Composable
internal fun ProvideNexoraMotion(content: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val resolver = context.contentResolver
    val preferences = remember(context) { context.getSharedPreferences("nexora_motion", 0) }

    fun motionEnabled() = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

    var enabled by remember(resolver) { mutableStateOf(motionEnabled()) }
    var haptics by remember(preferences) { mutableStateOf(preferences.getBoolean("haptics", true)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                enabled = motionEnabled()
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        enabled = motionEnabled()
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    val controls = MotionPreferences(haptics) { value ->
        haptics = value
        preferences.edit().putBoolean("haptics", value).apply()
    }
    CompositionLocalProvider(
        LocalNexoraMotionEnabled provides enabled,
        LocalMotionPreferences provides controls,
        content = content,
    )
}

@Composable
internal fun rememberNexoraHaptics(): (HapticFeedbackType) -> Unit {
    val feedback = LocalHapticFeedback.current
    val enabled = LocalMotionPreferences.current.haptics
    return remember(feedback, enabled) { { type -> if (enabled) feedback.performHapticFeedback(type) } }
}

@Composable
internal fun MotionHapticsSetting() {
    val preferences = LocalMotionPreferences.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(preferences.haptics, role = Role.Switch, onValueChange = preferences.updateHaptics),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Haptic feedback", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = preferences.haptics, onCheckedChange = null)
    }
}

/** Shares the click target's interaction source, without intercepting input or changing its bounds. */
@Composable
internal fun Modifier.motionPress(
    interactionSource: InteractionSource,
    enabled: Boolean = true,
    scale: Float = .97f,
): Modifier {
    if (!enabled || !LocalNexoraMotionEnabled.current) return this
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale = animateFloatAsState(
        targetValue = if (pressed) scale else 1f,
        animationSpec = NexoraMotion.spec(if (pressed) NexoraMotion.Instant else NexoraMotion.Fast),
        label = "Press scale",
    )
    return graphicsLayer {
        scaleX = pressScale.value
        scaleY = pressScale.value
    }
}

@Composable
internal fun Modifier.motionSheen(interactionSource: InteractionSource, shape: Shape): Modifier {
    if (!LocalNexoraMotionEnabled.current) return this
    val pressed by interactionSource.collectIsPressedAsState()
    val isDark = LocalNexoraDark.current
    val amount = animateFloatAsState(
        if (pressed) .10f else 0f,
        NexoraMotion.spec(if (pressed) NexoraMotion.Instant else NexoraMotion.Fast),
        label = "Press highlight",
    )
    return clip(shape).drawWithCache {
        val tint = if (isDark) Color.White else Color.Black
        val brush = Brush.linearGradient(listOf(tint, tint.copy(alpha = 0f)))
        onDrawWithContent {
            drawContent()
            if (amount.value > 0f) drawRect(brush, alpha = amount.value)
        }
    }
}

/** Keeps one interactive destination. Existing effects, launchers and dialogs dispose immediately. */
@Composable
internal fun MotionDestination(
    target: Any?,
    direction: Int = 1,
    modifier: Modifier = Modifier,
    duration: Int = NexoraMotion.Standard,
    content: @Composable () -> Unit,
) {
    val enabled = LocalNexoraMotionEnabled.current
    val layoutDirectionSign = if (LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Ltr) 1 else -1
    val phase = remember { Animatable(1f) }
    var rendered by remember { mutableStateOf(target) }
    var travel by remember { mutableIntStateOf(direction) }
    LaunchedEffect(target, enabled) {
        if (!enabled) {
            rendered = target
            phase.snapTo(1f)
        } else if (rendered != target) {
            if (phase.value == 1f) {
                travel = direction
                phase.snapTo(0f)
            }
            rendered = target
            phase.animateTo(1f, NexoraMotion.enter(duration))
        }
    }
    Box(modifier.graphicsLayer {
        val value = if (enabled) {
            if (rendered != target && phase.value == 1f) 0f else phase.value
        } else {
            1f
        }
        compositingStrategy = CompositingStrategy.ModulateAlpha
        val currentDirection = if (rendered != target && phase.value == 1f) direction else travel
        translationX = 12.dp.toPx() * currentDirection * layoutDirectionSign * (1f - value)
        alpha = .72f + .28f * value
    }) { content() }
}

@Composable
internal fun MotionProgress(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = ProgressIndicatorDefaults.linearColor,
    trackColor: Color = ProgressIndicatorDefaults.linearTrackColor,
) {
    val actual = progress.coerceIn(0f, 1f)
    val animated = animateFloatAsState(actual, NexoraMotion.spec(NexoraMotion.Smooth), label = "Progress")
    val enabled = LocalNexoraMotionEnabled.current
    LinearProgressIndicator(
        progress = { if (enabled) animated.value.coerceIn(0f, actual) else actual },
        modifier = modifier.semantics { progressBarRangeInfo = ProgressBarRangeInfo(actual, 0f..1f) },
        color = color,
        trackColor = trackColor,
    )
}
