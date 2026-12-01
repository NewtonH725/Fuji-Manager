package com.fujimanager.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val FujiDarkColorScheme = darkColorScheme(
    primary = Color(0xFFA8C7A5),
    onPrimary = Color(0xFF142114),
    primaryContainer = Color(0xFF283B27),
    onPrimaryContainer = Color(0xFFCDE8CA),
    secondary = Color(0xFF8CA68A),
    onSecondary = Color(0xFF162116),
    background = Color(0xFF111311),
    onBackground = Color(0xFFE3E5E2),
    surface = Color(0xFF181A18),
    onSurface = Color(0xFFE3E5E2),
    surfaceVariant = Color(0xFF232723),
    onSurfaceVariant = Color(0xFFC2C8C0),
    outline = Color(0xFF434942),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6)
)

@Composable
fun FujiManagerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FujiDarkColorScheme,
        content = content
    )
}
