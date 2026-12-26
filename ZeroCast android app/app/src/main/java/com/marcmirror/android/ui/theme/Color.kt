package com.marcmirror.android.ui.theme

import androidx.compose.ui.graphics.Color

// Deep obsidian base & soft refractive ambient tones (no neon/glow)
val GlassBackdropTop = Color(0xFF0A0C10)
val GlassBackdropBottom = Color(0xFF060709)
val GlassAmbientCool = Color(0xFF2B3A4E)
val GlassAmbientMist = Color(0xFF222E3C)
val GlassAmbientWarm = Color(0xFF2D2730)

// Translucent glass surface tints
val GlassFillHigh = Color(0x21FFFFFF)   // ~13% white sheen
val GlassFillMid = Color(0x10FFFFFF)    // ~6% white body
val GlassFillLow = Color(0x07FFFFFF)    // ~3% white depth
val GlassInnerFill = Color(0x0EFFFFFF)  // ~5.5% inner tile tint

// Specular rim & hairline border stops
val GlassRimTop = Color(0x42FFFFFF)     // ~26% specular highlight
val GlassRimMid = Color(0x1AFFFFFF)     // ~10% edge
val GlassRimBottom = Color(0x0DFFFFFF)  // ~5% bottom fade
val GlassRimFocused = Color(0x66FFFFFF) // ~40% focused input edge

// Typography
val GlassTextPrimary = Color(0xFFF5F6F8)
val GlassTextSecondary = Color(0xFF9EA5B2)
val GlassTextTertiary = Color(0xFF68707D)
val GlassTextDisabled = Color(0xFF525864)

// Primary frosted alabaster CTA
val GlassCtaTop = Color(0xFFFFFFFF)
val GlassCtaBottom = Color(0xFFDDE1E8)
val GlassCtaText = Color(0xFF0B0D11)

// Smoked ruby stop CTA
val GlassStopTop = Color(0x38C84B55)
val GlassStopBottom = Color(0x248E2E36)
val GlassStopRim = Color(0x55E27D84)
val GlassStopText = Color(0xFFF7C6CA)

// Semantic status indicators (restrained, crisp)
val StatusIdleDot = Color(0xFF6D7480)
val StatusPendingDot = Color(0xFFE0BA6C)
val StatusStreamingDot = Color(0xFF6EC487)
val StatusErrorDot = Color(0xFFE27A7D)
