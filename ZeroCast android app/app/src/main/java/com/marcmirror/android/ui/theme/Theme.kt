package com.marcmirror.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val LiquidGlassColorScheme = darkColorScheme(
    primary = GlassCtaTop,
    onPrimary = GlassCtaText,
    secondary = GlassTextSecondary,
    onSecondary = GlassBackdropBottom,
    background = GlassBackdropBottom,
    onBackground = GlassTextPrimary,
    surface = GlassBackdropTop,
    onSurface = GlassTextPrimary,
    surfaceVariant = GlassInnerFill,
    onSurfaceVariant = GlassTextSecondary,
    outline = GlassRimMid,
    outlineVariant = GlassRimBottom,
    error = StatusErrorDot,
    onError = GlassBackdropBottom,
)

@Composable
fun MarcMirrorAndroidTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = LiquidGlassColorScheme,
        typography = Typography,
        content = content,
    )
}
