package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Immutable
data class RouteSemanticColors(
    val proxy: Color,
    val proxyContainer: Color,
    val direct: Color,
    val directContainer: Color,
    val block: Color,
    val blockContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val borderSubtle: Color
)

val LocalRouteColors = staticCompositionLocalOf {
    RouteSemanticColors(
        proxy = CyanSignal,
        proxyContainer = CyanContainerDark,
        direct = EmeraldDirect,
        directContainer = EmeraldContainerDark,
        block = CoralBlock,
        blockContainer = CoralContainerDark,
        warning = AmberWarn,
        warningContainer = AmberContainerDark,
        borderSubtle = ObsidianOutline
    )
}

private val DarkColorScheme = darkColorScheme(
    primary = CyanSignal,
    onPrimary = Color(0xFF002026),
    primaryContainer = CyanContainerDark,
    onPrimaryContainer = Color(0xFF9DF0FF),
    secondary = EmeraldDirect,
    onSecondary = Color(0xFF002116),
    secondaryContainer = EmeraldContainerDark,
    onSecondaryContainer = Color(0xFF8FF5CC),
    tertiary = AmberWarn,
    onTertiary = Color(0xFF281800),
    tertiaryContainer = AmberContainerDark,
    onTertiaryContainer = Color(0xFFFDE68A),
    error = CoralBlock,
    onError = Color(0xFF31000C),
    errorContainer = CoralContainerDark,
    onErrorContainer = Color(0xFFFFB3C0),
    background = ObsidianBg,
    onBackground = ObsidianTextPrimary,
    surface = ObsidianSurface,
    onSurface = ObsidianTextPrimary,
    surfaceVariant = ObsidianSurfaceHigh,
    onSurfaceVariant = ObsidianTextSecondary,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceHigh,
    surfaceContainerHigh = ObsidianSurfaceHighest,
    surfaceContainerHighest = Color(0xFF263648),
    outline = ObsidianOutline,
    outlineVariant = ObsidianOutlineSubtle
)

private val LightColorScheme = lightColorScheme(
    primary = CyanSignalDark,
    onPrimary = Color.White,
    primaryContainer = CyanContainerLight,
    onPrimaryContainer = Color(0xFF003640),
    secondary = EmeraldDirectDark,
    onSecondary = Color.White,
    secondaryContainer = EmeraldContainerLight,
    onSecondaryContainer = Color(0xFF003827),
    tertiary = AmberWarnDark,
    onTertiary = Color.White,
    tertiaryContainer = AmberContainerLight,
    onTertiaryContainer = Color(0xFF452800),
    error = CoralBlockDark,
    onError = Color.White,
    errorContainer = CoralContainerLight,
    onErrorContainer = Color(0xFF4C0519),
    background = LightBg,
    onBackground = LightTextPrimary,
    surface = LightSurface,
    onSurface = LightTextPrimary,
    surfaceVariant = LightSurfaceHigh,
    onSurfaceVariant = LightTextSecondary,
    surfaceContainerLowest = LightSurface,
    surfaceContainerLow = LightBg,
    surfaceContainer = LightSurfaceHigh,
    surfaceContainerHigh = LightSurfaceHighest,
    surfaceContainerHighest = Color(0xFFD0DCE7),
    outline = LightOutline,
    outlineVariant = Color(0xFFE2E8F0)
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun TrustRouteTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val routeColors = if (darkTheme) {
        RouteSemanticColors(
            proxy = CyanSignal,
            proxyContainer = CyanContainerDark,
            direct = EmeraldDirect,
            directContainer = EmeraldContainerDark,
            block = CoralBlock,
            blockContainer = CoralContainerDark,
            warning = AmberWarn,
            warningContainer = AmberContainerDark,
            borderSubtle = ObsidianOutline
        )
    } else {
        RouteSemanticColors(
            proxy = CyanSignalDark,
            proxyContainer = CyanContainerLight,
            direct = EmeraldDirectDark,
            directContainer = EmeraldContainerLight,
            block = CoralBlockDark,
            blockContainer = CoralContainerLight,
            warning = AmberWarnDark,
            warningContainer = AmberContainerLight,
            borderSubtle = LightOutline
        )
    }

    CompositionLocalProvider(LocalRouteColors provides routeColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content
        )
    }
}
