package com.swiftdesk.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object SwiftPalette {
    val AccentPrimary = Color(0xFF2563EB)
    val AccentSoftDark = Color(0x292563EB)
    val AccentTextDark = Color(0xFF60A5FA)
    val Success = Color(0xFF10B981)
    val Warning = Color(0xFFF59E0B)
    val Danger = Color(0xFFEF4444)

    val DarkCanvas = Color(0xFF0B1020)
    val DarkSurface = Color(0xFF12192E)
    val DarkElevated = Color(0xFF1A2340)
    val DarkTextPrimary = Color(0xFFF8FAFC)
    val DarkTextSecondary = Color(0xFFCBD5E1)
    val DarkTextMuted = Color(0xFF94A3B8)

    val LightCanvas = Color(0xFFF4F7FB)
    val LightSurface = Color(0xFFFFFFFF)
    val LightElevated = Color(0xFFEEF2F8)
    val LightTextPrimary = Color(0xFF0F172A)
    val LightTextSecondary = Color(0xFF334155)
    val LightTextMuted = Color(0xFF475569)
}

private val DarkScheme = darkColorScheme(
    primary = SwiftPalette.AccentPrimary,
    onPrimary = Color.White,
    background = SwiftPalette.DarkCanvas,
    onBackground = SwiftPalette.DarkTextPrimary,
    surface = SwiftPalette.DarkSurface,
    onSurface = SwiftPalette.DarkTextPrimary,
    surfaceVariant = SwiftPalette.DarkElevated,
    onSurfaceVariant = SwiftPalette.DarkTextSecondary,
    error = SwiftPalette.Danger,
    onError = Color.White
)

private val LightScheme = lightColorScheme(
    primary = SwiftPalette.AccentPrimary,
    onPrimary = Color.White,
    background = SwiftPalette.LightCanvas,
    onBackground = SwiftPalette.LightTextPrimary,
    surface = SwiftPalette.LightSurface,
    onSurface = SwiftPalette.LightTextPrimary,
    surfaceVariant = SwiftPalette.LightElevated,
    onSurfaceVariant = SwiftPalette.LightTextSecondary,
    error = SwiftPalette.Danger,
    onError = Color.White
)

@Composable
fun SwiftDeskTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        content = content
    )
}
