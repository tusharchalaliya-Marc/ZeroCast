package com.marcmirror.android.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Clean deep-matte obsidian backdrop with restrained ambient depth near the top and CTA,
 * letting liquid-glass buttons and pills stand out sharply instead of washing over cards.
 */
@Composable
fun LiquidGlassBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val transition = rememberInfiniteTransition(label = "liquidAmbient")
    val drift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 16_000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "ambientDrift",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF0A0B0E), Color(0xFF07080A)),
                )
            ),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // Subtle slate depth behind top header & glass icon pills
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        GlassAmbientCool.copy(alpha = 0.28f),
                        Color.Transparent,
                    ),
                    center = Offset(
                        x = w * (0.24f + 0.08f * drift),
                        y = h * 0.08f,
                    ),
                    radius = w * 0.72f,
                ),
                radius = w * 0.72f,
                center = Offset(
                    x = w * (0.24f + 0.08f * drift),
                    y = h * 0.08f,
                ),
            )

            // Subtle depth behind bottom liquid-glass CTA button
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        GlassAmbientMist.copy(alpha = 0.22f),
                        Color.Transparent,
                    ),
                    center = Offset(
                        x = w * (0.50f + 0.06f * (drift - 0.5f)),
                        y = h * 0.92f,
                    ),
                    radius = w * 0.65f,
                ),
                radius = w * 0.65f,
                center = Offset(
                    x = w * (0.50f + 0.06f * (drift - 0.5f)),
                    y = h * 0.92f,
                ),
            )
        }

        content()
    }
}

/**
 * Clean solid matte-obsidian container surface so liquid-glass styling is reserved
 * for interactive buttons, pills, active tabs, and toggles.
 */
@Composable
fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 20.dp,
    fillBrush: Brush = Brush.verticalGradient(
        colors = listOf(Color(0xFF13151A), Color(0xFF101216)),
    ),
    borderBrush: Brush = Brush.verticalGradient(
        colors = listOf(Color(0xFF262A33), Color(0xFF1D2027)),
    ),
    content: @Composable BoxScope.() -> Unit,
) {
    val shape: Shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .clip(shape)
            .background(fillBrush, shape)
            .border(width = 1.dp, brush = borderBrush, shape = shape),
        content = content,
    )
}

/**
 * Tactile liquid-glass capsule button with smooth spring press compression.
 */
@Composable
fun LiquidGlassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.968f else 1f,
        animationSpec = spring(
            dampingRatio = 0.62f,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "ctaSpringScale",
    )

    val fillBrush = when {
        destructive -> Brush.verticalGradient(listOf(GlassStopTop, GlassStopBottom))
        enabled -> Brush.verticalGradient(listOf(GlassCtaTop, GlassCtaBottom))
        else -> Brush.verticalGradient(listOf(GlassFillMid, GlassFillLow))
    }

    val borderBrush = when {
        destructive -> Brush.linearGradient(listOf(GlassStopRim, GlassStopRim.copy(alpha = 0.2f)))
        enabled -> Brush.linearGradient(listOf(Color.White.copy(alpha = 0.8f), Color.White.copy(alpha = 0.25f)))
        else -> Brush.linearGradient(listOf(GlassRimMid, GlassRimBottom))
    }

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(CircleShape)
            .background(fillBrush, CircleShape)
            .border(1.dp, borderBrush, CircleShape)
            .drawBehind {
                if (enabled) {
                    drawLine(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = if (destructive) 0.25f else 0.72f),
                                Color.Transparent,
                            ),
                            startX = size.width * 0.14f,
                            endX = size.width * 0.86f,
                        ),
                        start = Offset(size.width * 0.14f, 1.dp.toPx()),
                        end = Offset(size.width * 0.86f, 1.dp.toPx()),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * Compact glass capsule pill used for view-only badge, network chip, and transport labels.
 */
@Composable
fun LiquidGlassPill(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.12f),
                        Color.White.copy(alpha = 0.05f),
                    ),
                ),
                CircleShape,
            )
            .border(
                width = 0.8.dp,
                brush = Brush.linearGradient(
                    colors = listOf(GlassRimTop.copy(alpha = 0.65f), GlassRimBottom),
                ),
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * Modifier adding a silky spring press feel to clickable glass rows/tiles.
 */
@Composable
fun Modifier.liquidPressScale(
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.975f else 1f,
        animationSpec = spring(
            dampingRatio = 0.66f,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "rowSpringScale",
    )
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = onClick,
        )
}

/**
 * Tactile pill toggle switch matching the dark obsidian liquid-glass aesthetic.
 */
@Composable
fun LiquidGlassToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val trackColor by animateColorAsState(
        targetValue = if (checked) Color(0xFF3E8BF2) else Color(0x28FFFFFF),
        animationSpec = tween(durationMillis = 200),
        label = "toggleTrackColor",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 0.dp,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "toggleThumbOffset",
    )
    val borderBrush = if (checked) {
        Brush.linearGradient(listOf(Color(0x888BC0FF), Color(0x333E8BF2)))
    } else {
        Brush.linearGradient(listOf(GlassRimTop.copy(alpha = 0.4f), GlassRimBottom))
    }

    Box(
        modifier = modifier
            .width(50.dp)
            .height(28.dp)
            .clip(CircleShape)
            .background(trackColor, CircleShape)
            .border(0.8.dp, borderBrush, CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = { onCheckedChange(!checked) },
            )
            .padding(3.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(22.dp)
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.White, Color(0xFFE7EAF0)),
                    ),
                    CircleShape,
                ),
        )
    }
}
