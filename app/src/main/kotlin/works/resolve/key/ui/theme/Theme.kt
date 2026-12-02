package works.resolve.key.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val LightScheme = neutralColorScheme(
    surface = Color(0xFFFAFAFA),
    onSurface = Color(0xFF181818),
    onSurfaceVariant = Color(0xFF505050),
    outline = Color(0xFF707070),
    outlineVariant = Color(0xFFD4D4D4),
    surfaceBright = Color.White,
    surfaceDim = Color(0xFFE1E1E1),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF5F5F5),
    surfaceContainer = Color(0xFFF0F0F0),
    surfaceContainerHigh = Color(0xFFEBEBEB),
    surfaceContainerHighest = Color(0xFFE5E5E5),
    errorContainer = Color(0xFFDEDEDE)
)

private val DarkScheme = neutralColorScheme(
    surface = Color(0xFF141414),
    onSurface = Color(0xFFF2F2F2),
    onSurfaceVariant = Color(0xFFBEBEBE),
    outline = Color(0xFF909090),
    outlineVariant = Color(0xFF424242),
    surfaceBright = Color(0xFF383838),
    surfaceDim = Color(0xFF141414),
    surfaceContainerLowest = Color(0xFF0E0E0E),
    surfaceContainerLow = Color(0xFF1A1A1A),
    surfaceContainer = Color(0xFF202020),
    surfaceContainerHigh = Color(0xFF272727),
    surfaceContainerHighest = Color(0xFF303030),
    errorContainer = Color(0xFF414141)
)

// Map every Material role so stock controls don't fall back to a colored accent.
private fun neutralColorScheme(
    surface: Color,
    onSurface: Color,
    onSurfaceVariant: Color,
    outline: Color,
    outlineVariant: Color,
    surfaceBright: Color,
    surfaceDim: Color,
    surfaceContainerLowest: Color,
    surfaceContainerLow: Color,
    surfaceContainer: Color,
    surfaceContainerHigh: Color,
    surfaceContainerHighest: Color,
    errorContainer: Color
): ColorScheme {
    val fixed = Color(0xFFE5E5E5)
    val fixedDim = Color(0xFFD4D4D4)
    val onFixed = Color(0xFF181818)
    val onFixedVariant = Color(0xFF505050)
    return ColorScheme(
        primary = onSurface,
        onPrimary = surface,
        primaryContainer = surfaceContainerHighest,
        onPrimaryContainer = onSurface,
        inversePrimary = surface,
        secondary = onSurface,
        onSecondary = surface,
        secondaryContainer = surfaceContainerHighest,
        onSecondaryContainer = onSurface,
        tertiary = onSurface,
        onTertiary = surface,
        tertiaryContainer = surfaceContainerHighest,
        onTertiaryContainer = onSurface,
        background = surface,
        onBackground = onSurface,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceContainerHighest,
        onSurfaceVariant = onSurfaceVariant,
        surfaceTint = surface,
        inverseSurface = onSurface,
        inverseOnSurface = surface,
        error = onSurface,
        onError = surface,
        errorContainer = errorContainer,
        onErrorContainer = onSurface,
        outline = outline,
        outlineVariant = outlineVariant,
        scrim = Color.Black,
        surfaceBright = surfaceBright,
        surfaceDim = surfaceDim,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceContainerHigh,
        surfaceContainerHighest = surfaceContainerHighest,
        surfaceContainerLow = surfaceContainerLow,
        surfaceContainerLowest = surfaceContainerLowest,
        primaryFixed = fixed,
        primaryFixedDim = fixedDim,
        onPrimaryFixed = onFixed,
        onPrimaryFixedVariant = onFixedVariant,
        secondaryFixed = fixed,
        secondaryFixedDim = fixedDim,
        onSecondaryFixed = onFixed,
        onSecondaryFixedVariant = onFixedVariant,
        tertiaryFixed = fixed,
        tertiaryFixedDim = fixedDim,
        onTertiaryFixed = onFixed,
        onTertiaryFixedVariant = onFixedVariant
    )
}

private val KeyTypography = Typography().let { defaults ->
    defaults.copy(
        titleLarge = defaults.titleLarge.copy(fontSize = 20.sp, fontWeight = FontWeight.Medium)
    )
}

/** A neutral Material theme that follows the Android light/dark setting. */
@Composable
fun KeyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme,
        typography = KeyTypography,
        content = content
    )
}
