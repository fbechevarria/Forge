package com.forge.creator5.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val ForgeDarkScheme = darkColorScheme(
    primary = Color(0xFFFF6B35),
    onPrimary = Color(0xFF1A0A00),
    primaryContainer = Color(0xFF4A1D0A),
    onPrimaryContainer = Color(0xFFFFDBCE),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF001E2C),
    background = Color(0xFF0F1115),
    onBackground = Color(0xFFE6EAF0),
    surface = Color(0xFF171A21),
    onSurface = Color(0xFFE6EAF0),
    surfaceVariant = Color(0xFF222733),
    onSurfaceVariant = Color(0xFFA0AABB),
    error = Color(0xFFF87171)
)

@Composable
fun ForgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ForgeDarkScheme,
        content = content
    )
}

