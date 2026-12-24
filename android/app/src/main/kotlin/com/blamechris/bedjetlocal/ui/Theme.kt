package com.blamechris.bedjetlocal.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Dark = darkColorScheme(
    primary = Color(0xFF8AB4F8),
    onPrimary = Color(0xFF05213F),
    primaryContainer = Color(0xFF1F3A5F),
    onPrimaryContainer = Color(0xFFD6E3FF),
    secondaryContainer = Color(0xFF2B3A4F),
    onSecondaryContainer = Color(0xFFD9E3F5),
    error = Color(0xFFD32F2F),
    onError = Color.White,
    errorContainer = Color(0xFF5C1A1A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0B0F14),
    onBackground = Color(0xFFE2E6EB),
    surface = Color(0xFF121820),
    onSurface = Color(0xFFE2E6EB),
    surfaceVariant = Color(0xFF1C2530),
    onSurfaceVariant = Color(0xFFB8C2CE),
)

/** Always dark: it is used at the bedside, at night. */
@Composable
fun BedJetTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Dark, content = content)
}
