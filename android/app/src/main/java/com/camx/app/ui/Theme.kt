package com.camx.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val CamxAccent = Color(0xFF35D0BA)
val CamxWarning = Color(0xFFFFB454)
val CamxDanger = Color(0xFFFF6B6B)
val CamxMuted = Color(0xFF8D98A8)

private val CamxColors = darkColorScheme(
    primary = CamxAccent,
    onPrimary = Color(0xFF00201C),
    primaryContainer = Color(0xFF0B4F46),
    onPrimaryContainer = Color(0xFFB5F4EA),
    secondary = Color(0xFF9CCAC2),
    onSecondary = Color(0xFF0A3732),
    secondaryContainer = Color(0xFF1C3B37),
    onSecondaryContainer = Color(0xFFC6EFE8),
    tertiary = CamxWarning,
    onTertiary = Color(0xFF3F2800),
    background = Color(0xFF0E1116),
    onBackground = Color(0xFFE4E8EE),
    surface = Color(0xFF151A21),
    onSurface = Color(0xFFE4E8EE),
    surfaceVariant = Color(0xFF1E252E),
    onSurfaceVariant = Color(0xFFB7C0CC),
    outline = Color(0xFF3A4553),
    outlineVariant = Color(0xFF2A333E),
    error = CamxDanger,
    onError = Color(0xFF3B0000),
    errorContainer = Color(0xFF5A1717),
    onErrorContainer = Color(0xFFFFDAD6),
)

@Composable
fun CamXTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CamxColors,
        content = content,
    )
}
