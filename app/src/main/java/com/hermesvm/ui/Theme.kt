package com.hermesvm.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val HermesDarkColors = darkColorScheme(
    primary = Color(0xFFE5C07B),
    onPrimary = Color(0xFF1A140B),
    secondary = Color(0xFF61AFEF),
    onSecondary = Color(0xFF0B1620),
    background = Color(0xFF0E1117),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF161B22),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF21262D),
    onSurfaceVariant = Color(0xFF9DA7B3),
    error = Color(0xFFF85149)
)

@Composable
fun HermesTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = HermesDarkColors,
        content = content
    )
}
