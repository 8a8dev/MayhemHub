package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Matched to hackrf.app's own palette so the native bar and the page read as one app.
private val DarkColorScheme =
  darkColorScheme(
    primary = Color(0xFF00A96E), // hackrf.app's "Connect" green
    onPrimary = Color.White,
    primaryContainer = Color(0xFF0B3D2C),
    onPrimaryContainer = Color(0xFFB7F5D9),
    secondary = Color(0xFF8FA3BF),
    onSecondary = Color(0xFF0A0B11),
    secondaryContainer = Color(0xFF172334), // hackrf.app card colour
    onSecondaryContainer = Color(0xFFE2E8F0),
    tertiary = Color(0xFF7DD3FC),
    onTertiary = Color(0xFF0A0B11),
    background = Color(0xFF0A0B11), // hackrf.app page background
    onBackground = Color.White,
    surface = Color(0xFF0A0B11),
    onSurface = Color.White,
    surfaceVariant = Color(0xFF172334),
    onSurfaceVariant = Color(0xFF9AA7B8),
    surfaceContainer = Color(0xFF131A26),
    surfaceContainerHigh = Color(0xFF172334),
    surfaceContainerHighest = Color(0xFF1E2B3F),
    outlineVariant = Color(0xFF1E2B3F),
  )

/** Always dark: the app is used next to a radio, often at night, and hackrf.app is dark too. */
@Composable
fun MayhemHubTheme(content: @Composable () -> Unit) {
  MaterialTheme(colorScheme = DarkColorScheme, typography = Typography, content = content)
}
