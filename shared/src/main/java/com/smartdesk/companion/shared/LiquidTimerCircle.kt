package com.smartdesk.companion.shared

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Shared glass-rimmed liquid timer circle (Reference A visual design):
 * - Dark neutral circle interior with subtle inner shadow and glossy glass rim
 * - Purple liquid during Focus phases; cool teal during Short/Long Break phases
 * - Two overlapping sine waves with distinct speeds & phases whose amplitude eases
 *   smoothly to flat near 0% and 100%, plus gentle rising bubbles
 * - Driven in the draw phase via [withFrameNanos] (zero per-frame recomposition of the screen)
 * - Supports reduced frame rate (~30 fps) or paused state for Night Schedule / screen-off care
 */
@Composable
fun LiquidTimerCircle(
    fillFractionProvider: () -> Float,
    centerText: String,
    phaseLabel: String,
    isBreakPhase: Boolean,
    animate: Boolean,
    reducedFrameRate: Boolean = false,
    completionShimmerProgress: Float = 0f,
    accentOverride: Color? = null,
    centerFontSize: TextUnit = 56.sp,
    labelFontSize: TextUnit = 16.sp,
    modifier: Modifier = Modifier
) {
    // Frame clock stored in a float state read ONLY inside Canvas draw lambda (draw-phase only)
    val waveTimeSec = remember { mutableFloatStateOf(0f) }

    LaunchedEffect(animate, reducedFrameRate) {
        if (!animate) return@LaunchedEffect
        var lastNanos = 0L
        var accumulatedNanos = 0L
        val minFrameIntervalNanos = if (reducedFrameRate) 33_333_333L else 0L // ~30 fps in night dim
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos == 0L) {
                    lastNanos = frameNanos
                } else {
                    val delta = (frameNanos - lastNanos).coerceIn(0L, 100_000_000L)
                    lastNanos = frameNanos
                    accumulatedNanos += delta
                    if (accumulatedNanos >= minFrameIntervalNanos) {
                        waveTimeSec.floatValue = (waveTimeSec.floatValue + accumulatedNanos / 1_000_000_000f) % 3600f
                        accumulatedNanos = 0L
                    }
                }
            }
        }
    }

    val frontTopColor = if (isBreakPhase) Color(0xFF2DD4BF) else (accentOverride ?: Color(0xFF9B6BFF))
    val frontBottomColor = if (isBreakPhase) Color(0xFF0F766E) else Color(0xFF4C1D95)
    val backColor = if (isBreakPhase) Color(0x8814B8A6) else Color(0x887C3AED)
    val rimGlowColor = if (isBreakPhase) Color(0x665EEAD4) else Color(0x66C4B5FD)

    val frontPath = remember { Path() }
    val backPath = remember { Path() }
    val clipCirclePath = remember { Path() }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val diameter = min(size.width, size.height)
            val radius = diameter / 2f
            val center = Offset(size.width / 2f, size.height / 2f)
            val inset = 6.dp.toPx()
            val innerRadius = (radius - inset).coerceAtLeast(1f)

            val fill = fillFractionProvider().coerceIn(0f, 1f)
            val t = waveTimeSec.floatValue

            // Soft outer halo shadow
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(rimGlowColor.copy(alpha = 0.20f + 0.25f * completionShimmerProgress), Color.Transparent),
                    center = center,
                    radius = radius * 1.06f
                ),
                radius = radius * 1.06f,
                center = center
            )

            // Dark neutral circle interior
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF1A1B22), Color(0xFF0D0E13)),
                    center = Offset(center.x, center.y - innerRadius * 0.25f),
                    radius = innerRadius * 1.25f
                ),
                radius = innerRadius,
                center = center
            )

            // Liquid clipped inside the glass circle
            clipCirclePath.reset()
            clipCirclePath.addOval(
                Rect(
                    left = center.x - innerRadius,
                    top = center.y - innerRadius,
                    right = center.x + innerRadius,
                    bottom = center.y + innerRadius
                )
            )

            clipPath(clipCirclePath) {
                if (fill > 0.001f) {
                    val leftX = center.x - innerRadius
                    val rightX = center.x + innerRadius
                    val topY = center.y - innerRadius
                    val bottomY = center.y + innerRadius
                    val liquidHeight = (innerRadius * 2f) * fill
                    val surfaceY = bottomY - liquidHeight

                    // Ease wave amplitude smoothly to flat near 0% and 100%
                    val edgeFactor = (min(fill, 1f - fill) / 0.12f).coerceIn(0f, 1f)
                    val baseAmp = (innerRadius * 0.055f) * edgeFactor
                    val steps = 48
                    val spanX = innerRadius * 2f
                    val dx = spanX / steps

                    // Back wave (slower, opposite direction)
                    backPath.reset()
                    backPath.moveTo(leftX, bottomY)
                    for (i in 0..steps) {
                        val x = leftX + i * dx
                        val nx = i.toFloat() / steps.toFloat()
                        val y = surfaceY +
                            sin(nx * 2.0 * PI * 1.15 - t * 1.45 + 1.1).toFloat() * (baseAmp * 1.15f)
                        backPath.lineTo(x, y)
                    }
                    backPath.lineTo(rightX, bottomY)
                    backPath.close()
                    drawPath(path = backPath, color = backColor)

                    // Front wave (two overlapping harmonics with vertical depth gradient)
                    frontPath.reset()
                    frontPath.moveTo(leftX, bottomY)
                    for (i in 0..steps) {
                        val x = leftX + i * dx
                        val nx = i.toFloat() / steps.toFloat()
                        val w1 = sin(nx * 2.0 * PI * 1.35 + t * 2.15).toFloat() * baseAmp
                        val w2 = sin(nx * 2.0 * PI * 2.40 - t * 1.30 + 0.7).toFloat() * (baseAmp * 0.35f)
                        frontPath.lineTo(x, surfaceY + w1 + w2)
                    }
                    frontPath.lineTo(rightX, bottomY)
                    frontPath.close()

                    drawPath(
                        path = frontPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(frontTopColor, frontBottomColor),
                            startY = (surfaceY - baseAmp * 2f).coerceAtLeast(topY),
                            endY = bottomY
                        )
                    )

                    // Subtle slow rising bubbles inside the liquid
                    if (animate && !reducedFrameRate && fill > 0.15f) {
                        for (b in 0 until 5) {
                            val progress = ((t * (0.14f + b * 0.03f) + b * 0.23f) % 1f)
                            val bx = leftX + spanX * (0.20f + b * 0.15f) +
                                sin(t * 1.4f + b * 1.9f).toFloat() * (innerRadius * 0.03f)
                            val by = bottomY - progress * (liquidHeight * 0.85f)
                            if (by > surfaceY + baseAmp * 1.5f) {
                                val br = (2.2f + (b % 3) * 1.3f).dp.toPx()
                                drawCircle(
                                    color = Color.White.copy(alpha = 0.18f * (1f - progress)),
                                    radius = br,
                                    center = Offset(bx, by)
                                )
                            }
                        }
                    }
                }

                // Completion shimmer overlay
                if (completionShimmerProgress > 0.01f) {
                    drawCircle(
                        color = Color.White.copy(alpha = 0.22f * completionShimmerProgress),
                        radius = innerRadius,
                        center = center
                    )
                }

                // Subtle top-left glass specular highlight
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color.White.copy(alpha = 0.12f), Color.Transparent),
                        center = Offset(center.x - innerRadius * 0.35f, center.y - innerRadius * 0.42f),
                        radius = innerRadius * 0.65f
                    ),
                    radius = innerRadius,
                    center = center
                )
            }

            // Glass rim stroke
            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.45f),
                        rimGlowColor,
                        Color.White.copy(alpha = 0.14f)
                    ),
                    start = Offset(center.x - innerRadius, center.y - innerRadius),
                    end = Offset(center.x + innerRadius, center.y + innerRadius)
                ),
                radius = innerRadius,
                center = center,
                style = Stroke(width = 3.dp.toPx())
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = centerText,
                color = Color.White,
                fontSize = centerFontSize,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Text(
                text = phaseLabel,
                color = Color.White.copy(alpha = 0.78f),
                fontSize = labelFontSize,
                fontWeight = FontWeight.Medium
            )
        }
    }
}
