package com.example.elevatorvision.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
internal data class ElevatorColors(
    val light: Boolean,
    val background: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val sheet: Color,
    val outline: Color,
    val blue: Color,
    val blueText: Color,
    val blueSoft: Color,
    val orange: Color,
    val green: Color,
    val greenSoft: Color,
    val danger: Color,
    val accentCard: Color,
    val sheetHandle: Color,
    val freezeBg: Color,
    val freezeFg: Color,
    val offlineBg: Color,
    val offlineFg: Color,
    val textPrimary: Color,
    val textMuted: Color,
    val textSecondary: Color,
    val textTertiary: Color
) {
    val cameraBackdrop: Color get() = if (light) Color(0xFF182331) else Color.Black
    val cameraBar: Color get() = if (light) surface else Color.Black.copy(alpha = 0.72f)
    val cameraControls: Color get() = if (light) surface else Color.Black.copy(alpha = 0.86f)
    val cameraButton: Color get() = if (light) surfaceVariant else Color.White.copy(alpha = 0.12f)
    val selectedBg: Color get() = if (light) blueSoft else textPrimary
    val selectedFg: Color get() = if (light) blueText else background
}

internal val DarkElevatorColors = ElevatorColors(
    light = false,
    background = Color(0xFF0A0E14),
    surface = Color(0xFF141A22),
    surfaceVariant = Color(0xFF1C232C),
    sheet = Color(0xFF161D25),
    outline = Color(0xFF2A3440),
    blue = Color(0xFF2E9BF0),
    blueText = Color(0xFF7CC4FA),
    blueSoft = Color(0xFF12293D),
    orange = Color(0xFFF7941D),
    green = Color(0xFF4CAF50),
    greenSoft = Color(0xFF1A3327),
    danger = Color(0xFFFF5252),
    accentCard = Color(0xFF1A6FB8),
    sheetHandle = Color(0xFF3A4552),
    freezeBg = Color(0xFF3A1518),
    freezeFg = Color(0xFFFF8A8A),
    offlineBg = Color(0xFF3A2810),
    offlineFg = Color(0xFFFFB25C),
    textPrimary = Color(0xFFEDF1F5),
    textMuted = Color(0xFFB7C2CE),
    textSecondary = Color(0xFF8E9BAA),
    textTertiary = Color(0xFF5B6675)
)

internal val LightElevatorColors = ElevatorColors(
    light = true,
    background = Color(0xFFF2F5F9),
    surface = Color.White,
    surfaceVariant = Color(0xFFE9EFF6),
    sheet = Color.White,
    outline = Color(0xFFD9E2EC),
    blue = Color(0xFF145EB4),
    blueText = Color(0xFF145BA7),
    blueSoft = Color(0xFFE6F0FC),
    orange = Color(0xFF94440D),
    green = Color(0xFF20754B),
    greenSoft = Color(0xFFE7F4ED),
    danger = Color(0xFFBA263B),
    accentCard = Color(0xFF145EB4),
    sheetHandle = Color(0xFFBAC8D7),
    freezeBg = Color(0xFFFCE7EA),
    freezeFg = Color(0xFFA12C41),
    offlineBg = Color(0xFFFFF0DF),
    offlineFg = Color(0xFF94440D),
    textPrimary = Color(0xFF13243A),
    textMuted = Color(0xFF4E6077),
    textSecondary = Color(0xFF4E6077),
    textTertiary = Color(0xFF51647A)
)

internal val LocalElevatorColors = staticCompositionLocalOf { DarkElevatorColors }

// Detection marks sit on camera pixels in both themes.
val DetectionAccent = Color(0xFF29E0E8)
internal val DetectionLabelBackground = Color(0xFF0A0E14)
