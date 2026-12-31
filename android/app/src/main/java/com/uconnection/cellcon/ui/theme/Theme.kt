package com.uconnection.cellcon.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF0E6BA8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E9FA),
    onPrimaryContainer = Color(0xFF001E36),
    secondary = Color(0xFF00796B),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCDEBE6),
    onSecondaryContainer = Color(0xFF00201C),
    background = Color(0xFFF7F9FC),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFEBF0F5),
    onSurface = Color(0xFF141C24),
    onSurfaceVariant = Color(0xFF4B5866),
    error = Color(0xFFB3261E),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7CC4FA),
    onPrimary = Color(0xFF003258),
    primaryContainer = Color(0xFF00497D),
    onPrimaryContainer = Color(0xFFD6E9FA),
    secondary = Color(0xFF6DD4C5),
    onSecondary = Color(0xFF003730),
    secondaryContainer = Color(0xFF005046),
    onSecondaryContainer = Color(0xFFCDEBE6),
    background = Color(0xFF0E141A),
    surface = Color(0xFF151E26),
    surfaceVariant = Color(0xFF202C37),
    onSurface = Color(0xFFE6ECF2),
    onSurfaceVariant = Color(0xFF9EB0C2),
    error = Color(0xFFF2B8B5),
)

@Composable
fun CellConTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
