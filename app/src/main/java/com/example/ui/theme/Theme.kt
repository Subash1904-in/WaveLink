package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val WaveDarkColorScheme = darkColorScheme(
    primary = WaveColors.PureWhite,
    onPrimary = WaveColors.AmoledBlack,
    primaryContainer = WaveColors.ObsidianElevated,
    onPrimaryContainer = WaveColors.PureWhite,
    secondary = WaveColors.BrushedSilver,
    onSecondary = WaveColors.AmoledBlack,
    secondaryContainer = WaveColors.ObsidianContainer,
    onSecondaryContainer = WaveColors.BrushedSilver,
    tertiary = WaveColors.AshSilver,
    onTertiary = WaveColors.AmoledBlack,
    background = WaveColors.AmoledBlack,
    onBackground = WaveColors.PureWhite,
    surface = WaveColors.AmoledBlack,
    onSurface = WaveColors.PureWhite,
    surfaceVariant = WaveColors.ObsidianContainer,
    onSurfaceVariant = WaveColors.AshSilver,
    surfaceContainerLowest = WaveColors.AmoledBlack,
    surfaceContainerLow = WaveColors.ObsidianSurface,
    surfaceContainer = WaveColors.ObsidianContainer,
    surfaceContainerHigh = WaveColors.ObsidianElevated,
    outline = WaveColors.HairlineBright,
    outlineVariant = WaveColors.HairlineStroke,
    error = WaveColors.AlertCoral,
    onError = WaveColors.PureWhite,
    errorContainer = WaveColors.AlertCoralContainer,
    onErrorContainer = WaveColors.AlertCoral
)

private val WaveShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun WaveLinkTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = WaveDarkColorScheme,
        typography = WaveTypography,
        shapes = WaveShapes,
        content = content
    )
}
