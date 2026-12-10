package com.example.elevatorvision.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color

private fun ColorScheme.withElevatorColors(colors: ElevatorColors) = copy(
    primary = colors.blue,
    onPrimary = Color.White,
    secondary = colors.orange,
    onSecondary = Color.White,
    tertiary = colors.green,
    onTertiary = Color.White,
    background = colors.background,
    onBackground = colors.textPrimary,
    surface = colors.surface,
    onSurface = colors.textPrimary,
    surfaceVariant = colors.surfaceVariant,
    onSurfaceVariant = colors.textSecondary,
    outline = colors.outline,
    error = colors.danger,
    onError = Color.White
)

private val DarkScheme = darkColorScheme().withElevatorColors(DarkElevatorColors)
private val LightScheme = lightColorScheme(
    primaryContainer = LightElevatorColors.blueSoft,
    onPrimaryContainer = LightElevatorColors.blueText,
    surfaceContainerHigh = LightElevatorColors.surface
).withElevatorColors(LightElevatorColors)

@Composable
fun ElevatorVisionTheme(
    light: Boolean = false,
    content: @Composable () -> Unit
) {
    val colors = if (light) LightElevatorColors else DarkElevatorColors
    CompositionLocalProvider(LocalElevatorColors provides colors) {
        MaterialTheme(
            colorScheme = if (light) LightScheme else DarkScheme,
            typography = Typography,
            content = content
        )
    }
}
