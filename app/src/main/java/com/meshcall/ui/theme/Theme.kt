package com.meshcall.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Fallback palette (teal) for phones without Material You dynamic color (Android 11 and below).
private val Light = lightColorScheme(
    primary = Color(0xFF006B5A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF9FF5DF),
    onPrimaryContainer = Color(0xFF00201A),
    secondary = Color(0xFF4A635C),
    secondaryContainer = Color(0xFFCCE8DF),
    tertiary = Color(0xFF436278),
    tertiaryContainer = Color(0xFFC8E6FF),
    error = Color(0xFFBA1A1A),
    background = Color(0xFFF5FBF7),
    surface = Color(0xFFF5FBF7),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF83D8C3),
    onPrimary = Color(0xFF00382E),
    primaryContainer = Color(0xFF005143),
    onPrimaryContainer = Color(0xFF9FF5DF),
    secondary = Color(0xFFB1CCC3),
    secondaryContainer = Color(0xFF334B45),
    tertiary = Color(0xFFAACBE4),
    tertiaryContainer = Color(0xFF2A4A5F),
    error = Color(0xFFFFB4AB),
    background = Color(0xFF0F1513),
    surface = Color(0xFF0F1513),
)

/** Colors for call actions; kept fixed so "answer" is always green and "hang up" always red. */
object CallColors {
    val answer = Color(0xFF1E8E3E)
    val hangUp = Color(0xFFD93025)
}

@Composable
fun MeshCallTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
