package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.example.domain.model.ThemeMode

@Immutable
data class ShareLishSemanticColors(
    val connected: Color,
    val connectedContainer: Color,
    val disconnected: Color,
    val disconnectedContainer: Color,
    val mutedText: Color,
    val cardBorder: Color,
    val subtleSurface: Color
)

private val LightSemanticColors = ShareLishSemanticColors(
    connected = StatusConnectedLight,
    connectedContainer = StatusConnectedContainerLight,
    disconnected = StatusDisconnectedLight,
    disconnectedContainer = StatusDisconnectedContainerLight,
    mutedText = ShareLishInkMuted,
    cardBorder = ShareLishOutlineVariantLight,
    subtleSurface = ShareLishSurfaceIce
)

private val DarkSemanticColors = ShareLishSemanticColors(
    connected = StatusConnectedDark,
    connectedContainer = StatusConnectedContainerDark,
    disconnected = StatusDisconnectedDark,
    disconnectedContainer = StatusDisconnectedContainerDark,
    mutedText = ShareLishDarkTextMuted,
    cardBorder = ShareLishDarkOutlineVariant,
    subtleSurface = ShareLishDarkSurfaceHigh
)

val LocalShareLishColors = staticCompositionLocalOf { LightSemanticColors }

private val LightColorScheme = lightColorScheme(
    primary = ShareLishBlue,
    onPrimary = ShareLishWhite,
    primaryContainer = ShareLishSurfaceIce,
    onPrimaryContainer = ShareLishInk,
    secondary = ShareLishBlueDeep,
    onSecondary = ShareLishWhite,
    secondaryContainer = ShareLishSurfaceIceAlt,
    onSecondaryContainer = ShareLishInk,
    tertiary = ShareLishInk,
    onTertiary = ShareLishWhite,
    background = ShareLishWhite,
    onBackground = ShareLishInk,
    surface = ShareLishWhite,
    onSurface = ShareLishInk,
    surfaceVariant = ShareLishSurfaceIce,
    onSurfaceVariant = ShareLishInkMuted,
    surfaceContainerLowest = ShareLishWhite,
    surfaceContainerLow = Color(0xFFF6FBFE),
    surfaceContainer = ShareLishSurfaceIce,
    surfaceContainerHigh = ShareLishSurfaceIceAlt,
    surfaceContainerHighest = Color(0xFFCFE6F2),
    outline = ShareLishOutlineLight,
    outlineVariant = ShareLishOutlineVariantLight,
    error = StatusErrorLight,
    onError = ShareLishWhite,
    errorContainer = StatusErrorContainerLight,
    onErrorContainer = Color(0xFF410002)
)

private val DarkColorScheme = darkColorScheme(
    primary = ShareLishBlueBright,
    onPrimary = ShareLishDarkBackground,
    primaryContainer = ShareLishDarkSurfaceHigh,
    onPrimaryContainer = ShareLishDarkText,
    secondary = ShareLishBlue,
    onSecondary = ShareLishWhite,
    secondaryContainer = ShareLishDarkSurfaceHigher,
    onSecondaryContainer = ShareLishDarkText,
    tertiary = ShareLishSurfaceIce,
    onTertiary = ShareLishInk,
    background = ShareLishDarkBackground,
    onBackground = ShareLishDarkText,
    surface = ShareLishDarkBackground,
    onSurface = ShareLishDarkText,
    surfaceVariant = ShareLishDarkSurface,
    onSurfaceVariant = ShareLishDarkTextMuted,
    surfaceContainerLowest = Color(0xFF0A161E),
    surfaceContainerLow = ShareLishDarkSurface,
    surfaceContainer = ShareLishDarkSurfaceHigh,
    surfaceContainerHigh = ShareLishDarkSurfaceHigher,
    surfaceContainerHighest = Color(0xFF2B4D62),
    outline = ShareLishDarkOutline,
    outlineVariant = ShareLishDarkOutlineVariant,
    error = StatusErrorDark,
    onError = Color(0xFF690005),
    errorContainer = StatusErrorContainerDark,
    onErrorContainer = Color(0xFFFFDAD6)
)

object ShareLishTheme {
    val semanticColors: ShareLishSemanticColors
        @Composable get() = LocalShareLishColors.current
}

@Composable
fun ShareLishTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val useDarkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val colorScheme = if (useDarkTheme) DarkColorScheme else LightColorScheme
    val semanticColors = if (useDarkTheme) DarkSemanticColors else LightSemanticColors

    CompositionLocalProvider(LocalShareLishColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = ShareLishTypography,
            shapes = ShareLishShapes,
            content = content
        )
    }
}
