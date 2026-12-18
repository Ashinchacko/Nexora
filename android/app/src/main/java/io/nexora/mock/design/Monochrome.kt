package io.nexora.mock.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.nexora.mock.settings.Appearance

private val Monochrome = darkColorScheme(
    primary = Color(0xFFEEEEEE), onPrimary = Color(0xFF111111),
    primaryContainer = Color(0xFF383838), onPrimaryContainer = Color(0xFFF5F5F5),
    inversePrimary = Color(0xFF444444),
    secondary = Color(0xFFD2D2D2), onSecondary = Color(0xFF1C1C1C),
    secondaryContainer = Color(0xFF2A2A2A), onSecondaryContainer = Color(0xFFF5F5F5),
    tertiary = Color(0xFF909090), onTertiary = Color(0xFF101010),
    tertiaryContainer = Color(0xFF303030), onTertiaryContainer = Color(0xFFF5F5F5),
    background = Color.Black, onBackground = Color(0xFFF5F5F5),
    surface = Color(0xFF141414), onSurface = Color(0xFFF5F5F5),
    surfaceVariant = Color(0xFF2A2A2A), onSurfaceVariant = Color(0xFFB0B0B0),
    surfaceTint = Color(0xFFEEEEEE), inverseSurface = Color(0xFFECECEC), inverseOnSurface = Color(0xFF171717),
    surfaceDim = Color(0xFF080808), surfaceBright = Color(0xFF383838),
    surfaceContainerLowest = Color(0xFF080808), surfaceContainerLow = Color(0xFF141414),
    surfaceContainer = Color(0xFF1C1C1C), surfaceContainerHigh = Color(0xFF232323),
    surfaceContainerHighest = Color(0xFF2A2A2A),
    outline = Color(0xFF808080), outlineVariant = Color(0xFF353535),
    error = Color(0xFFFFB1A8), onError = Color(0xFF3B0804),
    errorContainer = Color(0xFF4D1A15), onErrorContainer = Color(0xFFFFDAD4),
    scrim = Color.Black,
)

// Existing explicit light and follow-system preferences use the same achromatic design.
private val MonochromeLight = lightColorScheme(
    primary = Color(0xFF252525), onPrimary = Color.White,
    primaryContainer = Color(0xFFE2E2E2), onPrimaryContainer = Color(0xFF171717),
    inversePrimary = Color(0xFFE8E8E8),
    secondary = Color(0xFF515151), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE5E5E5), onSecondaryContainer = Color(0xFF202020),
    tertiary = Color(0xFF666666), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE1E1E1), onTertiaryContainer = Color(0xFF202020),
    background = Color(0xFFFAFAFA), onBackground = Color(0xFF171717),
    surface = Color(0xFFF3F3F3), onSurface = Color(0xFF171717),
    surfaceVariant = Color(0xFFE6E6E6), onSurfaceVariant = Color(0xFF525252),
    surfaceTint = Color(0xFF252525), inverseSurface = Color(0xFF232323), inverseOnSurface = Color(0xFFF5F5F5),
    surfaceDim = Color(0xFFDCDCDC), surfaceBright = Color.White,
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF5F5F5),
    surfaceContainer = Color(0xFFEDEDED), surfaceContainerHigh = Color(0xFFE8E8E8),
    surfaceContainerHighest = Color(0xFFE0E0E0),
    outline = Color(0xFF666666), outlineVariant = Color(0xFFCDCDCD),
    error = Color(0xFF9C2118), onError = Color.White,
    errorContainer = Color(0xFFFFDAD4), onErrorContainer = Color(0xFF3B0804),
    scrim = Color.Black,
)

internal object NexoraShape {
    val Card = RoundedCornerShape(16.dp)
    val Small = RoundedCornerShape(12.dp)
    val Sheet = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    val Pill = RoundedCornerShape(50)
}

private val MonochromeShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = NexoraShape.Small,
    medium = NexoraShape.Card,
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

internal val LocalNexoraDark = staticCompositionLocalOf { true }

@Composable
internal fun NexoraTheme(theme: Appearance = Appearance.Mocha, content: @Composable () -> Unit) {
    val dark = when (theme) {
        Appearance.Mocha -> true
        Appearance.Latte -> false
        Appearance.System -> isSystemInDarkTheme()
    }
    CompositionLocalProvider(LocalNexoraDark provides dark) {
        MaterialTheme(
            colorScheme = if (dark) Monochrome else MonochromeLight,
            shapes = MonochromeShapes,
            content = content,
        )
    }
}

private val DarkCard = Brush.linearGradient(
    0f to Color(0xFF292929), .5f to Color(0xFF1B1B1B), 1f to Color(0xFF101010),
)
private val DarkElevated = Brush.linearGradient(
    0f to Color(0xFF303030), .5f to Color(0xFF222222), 1f to Color(0xFF151515),
)
private val LightCard = Brush.linearGradient(
    0f to Color.White, .52f to Color(0xFFF2F2F2), 1f to Color(0xFFE4E4E4),
)
private val LightElevated = Brush.linearGradient(
    0f to Color.White, .5f to Color(0xFFF6F6F6), 1f to Color(0xFFEAEAEA),
)
private val Silver = Brush.verticalGradient(listOf(Color(0xFFF8F8F8), Color(0xFFD5D5D5)))
private val Graphite = Brush.verticalGradient(listOf(Color(0xFF383838), Color(0xFF1B1B1B)))

@Composable
internal fun surfaceBrush(elevated: Boolean = false): Brush = when {
    LocalNexoraDark.current -> if (elevated) DarkElevated else DarkCard
    else -> if (elevated) LightElevated else LightCard
}

@Composable
internal fun actionBrush(): Brush = if (LocalNexoraDark.current) Silver else Graphite

@Composable
internal fun attentionColor(critical: Boolean = false): Color =
    if (critical) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
