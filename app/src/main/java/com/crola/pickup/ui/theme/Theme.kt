package com.crola.pickup.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

val LocalPickupColors = staticCompositionLocalOf { LightColors }

/** `Tokens.colors` is the only way UI code reads colour. */
object Tokens {
    val colors: PickupColors
        @Composable
        @ReadOnlyComposable
        get() = LocalPickupColors.current
}

@Composable
fun PickupTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val c = if (darkTheme) DarkColors else LightColors
    val scheme = remember(darkTheme) {
        if (darkTheme) {
            darkColorScheme(
                primary = c.accent,
                onPrimary = c.onAccent,
                primaryContainer = c.accentSoft,
                onPrimaryContainer = c.ink,
                secondary = c.inkSoft,
                onSecondary = c.paper,
                secondaryContainer = c.surfaceAlt,
                onSecondaryContainer = c.ink,
                tertiary = c.warn,
                background = c.paper,
                onBackground = c.ink,
                surface = c.surface,
                onSurface = c.ink,
                surfaceVariant = c.surfaceAlt,
                onSurfaceVariant = c.inkSoft,
                surfaceTint = c.accent,
                inverseSurface = c.ink,
                inverseOnSurface = c.paper,
                error = c.danger,
                onError = c.onDanger,
                outline = c.hairline,
                outlineVariant = c.hairline,
                scrim = c.scrim,
                surfaceBright = c.surface,
                surfaceDim = c.paper,
                surfaceContainerLowest = c.paper,
                surfaceContainerLow = c.surface,
                surfaceContainer = c.surface,
                surfaceContainerHigh = c.surfaceAlt,
                surfaceContainerHighest = c.surfaceAlt,
            )
        } else {
            lightColorScheme(
                primary = c.accent,
                onPrimary = c.onAccent,
                primaryContainer = c.accentSoft,
                onPrimaryContainer = c.ink,
                secondary = c.inkSoft,
                onSecondary = c.paper,
                secondaryContainer = c.surfaceAlt,
                onSecondaryContainer = c.ink,
                tertiary = c.warn,
                background = c.paper,
                onBackground = c.ink,
                surface = c.surface,
                onSurface = c.ink,
                surfaceVariant = c.surfaceAlt,
                onSurfaceVariant = c.inkSoft,
                surfaceTint = c.accent,
                inverseSurface = c.ink,
                inverseOnSurface = c.paper,
                error = c.danger,
                onError = c.onDanger,
                outline = c.hairline,
                outlineVariant = c.hairline,
                scrim = c.scrim,
                surfaceBright = c.surface,
                surfaceDim = c.paper,
                surfaceContainerLowest = c.surface,
                surfaceContainerLow = c.surface,
                surfaceContainer = c.surface,
                surfaceContainerHigh = c.surfaceAlt,
                surfaceContainerHighest = c.surfaceAlt,
            )
        }
    }
    CompositionLocalProvider(LocalPickupColors provides c) {
        MaterialTheme(colorScheme = scheme, typography = Typography(), content = content)
    }
}

@Suppress("unused")
private val unusedColor = Color.Transparent
