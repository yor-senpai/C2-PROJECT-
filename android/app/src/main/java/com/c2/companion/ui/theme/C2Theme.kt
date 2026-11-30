package com.c2.companion.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object C2Colors {
    val VoidBg = Color(0xFF0F0A1A)
    val GlassSurface = Color(0xCC1B1230)
    val GlassBorder = Color(0x44A855F7)
    val PrimaryPurple = Color(0xFF9333EA)
    val AccentViolet = Color(0xFFC084FC)
    val TextPrimary = Color(0xFFF5F3FF)
    val TextMuted = Color(0xFFA78BFA)
    val StatusSuccess = Color(0xFF34D399)
    val StatusWarning = Color(0xFFFBBF24)
    val StatusError = Color(0xFFF87171)
}

private val C2ColorScheme = darkColorScheme(
    primary = C2Colors.PrimaryPurple,
    secondary = C2Colors.AccentViolet,
    background = C2Colors.VoidBg,
    surface = C2Colors.GlassSurface,
    onPrimary = Color.White,
    onBackground = C2Colors.TextPrimary,
    onSurface = C2Colors.TextPrimary,
)

@Composable
fun C2Theme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = C2ColorScheme,
        content = content,
    )
}
