package com.tanghuang.silentledger.ui.weather

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette
import com.tanghuang.silentledger.weather.WeatherCondition
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

private data class WeatherParticle(
    val xFraction: Float,
    val yFraction: Float,
    val speed: Float,
    val size: Float,
    val phase: Float,
    val alpha: Float,
)

/**
 * Live 60-120fps Compose Canvas weather sky.
 * Automatically suspends animation when the Activity leaves RESUMED (zero background battery drain).
 *
 * - In Daytime (Style A): renders full-screen atmospheric weather canvas behind frosted cards.
 * - In Nighttime (Style C): renders upper 52% OLED ambient weather sky fading seamlessly into #0C0F16.
 */
@Composable
fun LiveWeatherBackground(
    condition: WeatherCondition,
    modifier: Modifier = Modifier,
) {
    val palette = LocalSilentPalette.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val particles = remember {
        val rng = Random(20261227)
        List(64) {
            WeatherParticle(
                xFraction = rng.nextFloat(),
                yFraction = rng.nextFloat(),
                speed = 0.45f + rng.nextFloat() * 0.85f,
                size = 1.4f + rng.nextFloat() * 2.6f,
                phase = rng.nextFloat() * (2f * PI.toFloat()),
                alpha = 0.25f + rng.nextFloat() * 0.6f,
            )
        }
    }

    var elapsedSeconds by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var lastNanos = 0L
            while (true) {
                withFrameNanos { frameNanos ->
                    if (lastNanos != 0L) {
                        val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                        elapsedSeconds += dt
                    }
                    lastNanos = frameNanos
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.screenBase),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val activeHeight = if (palette.isNightNocturne) h * 0.56f else h
            val t = elapsedSeconds

            // 1. Sky gradient
            drawRect(
                brush = Brush.linearGradient(
                    colors = palette.skyStops,
                    start = Offset(0f, 0f),
                    end = Offset(w * 0.35f, activeHeight),
                ),
                size = Size(w, activeHeight),
            )

            // 2. Weather phenomena
            when (condition) {
                WeatherCondition.RAIN -> {
                    val mistCenter = Offset(w * 0.78f, activeHeight * 0.16f)
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0x28BAE6FD), Color.Transparent),
                            center = mistCenter,
                            radius = w * 0.75f,
                        ),
                        size = Size(w, activeHeight),
                    )
                    val rainAlphaScale = if (palette.isNightNocturne) 0.50f else 0.68f
                    particles.forEach { p ->
                        val dropY = ((p.yFraction + t * (0.42f + p.speed * 0.36f)) % 1.15f - 0.08f) * activeHeight
                        val dropX = ((p.xFraction - t * 0.11f * p.speed) % 1f + 1f) % 1f * w
                        val length = 18f + p.size * 8f
                        drawLine(
                            color = Color(0xFFD7ECFF).copy(alpha = (p.alpha * rainAlphaScale).coerceIn(0f, 1f)),
                            start = Offset(dropX, dropY),
                            end = Offset(dropX - length * 0.24f, dropY + length),
                            strokeWidth = 2.1f,
                            cap = StrokeCap.Round,
                        )
                    }
                }

                WeatherCondition.SUNNY -> {
                    val sunCenter = Offset(
                        x = w * 0.82f + sin(t * 0.45f) * 14f,
                        y = activeHeight * 0.12f + cos(t * 0.35f) * 9f,
                    )
                    val haloCore = if (palette.isNightNocturne) Color(0x40FDE047) else Color(0x94FFF8D6)
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(haloCore, Color(0x2EFEF08A), Color.Transparent),
                            center = sunCenter,
                            radius = w * 0.85f,
                        ),
                        size = Size(w, activeHeight),
                    )
                    particles.take(26).forEach { p ->
                        val px = ((p.xFraction * w + sin(t * 0.55f + p.phase) * 26f) % w + w) % w
                        val py = (((p.yFraction - t * 0.025f * p.speed) % 1f + 1f) % 1f) * activeHeight
                        val pulse = 0.20f + 0.38f * abs(sin(t * 1.1f + p.phase))
                        drawCircle(
                            color = Color(0xFFFFFCE6).copy(alpha = pulse),
                            radius = p.size * 1.5f,
                            center = Offset(px, py),
                        )
                    }
                }

                WeatherCondition.CLOUDY -> {
                    val cloudAlpha = if (palette.isNightNocturne) 0.13f else 0.26f
                    for (i in 0 until 6) {
                        val rx = w * (0.34f + i * 0.06f)
                        val span = w + rx * 2f
                        val cx = ((t * (14f + i * 5f) + i * 210f) % span) - rx
                        val cy = activeHeight * (0.10f + i * 0.13f) + sin(t * 0.32f + i) * 10f
                        drawOval(
                            brush = Brush.radialGradient(
                                colors = listOf(Color.White.copy(alpha = cloudAlpha), Color.Transparent),
                                center = Offset(cx, cy),
                                radius = rx,
                            ),
                            topLeft = Offset(cx - rx, cy - rx * 0.42f),
                            size = Size(rx * 2f, rx * 0.84f),
                        )
                    }
                }

                WeatherCondition.CLEAR_NIGHT -> {
                    val moonCenter = Offset(w * 0.82f, activeHeight * 0.14f)
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0x45C7D2FE), Color(0x18818CF8), Color.Transparent),
                            center = moonCenter,
                            radius = w * 0.62f,
                        ),
                        size = Size(w, activeHeight),
                    )
                    particles.take(46).forEach { p ->
                        val sx = p.xFraction * w
                        val sy = p.yFraction * activeHeight * 0.78f
                        val twinkle = 0.18f + 0.72f * abs(sin(t * (0.65f + p.speed * 0.5f) + p.phase))
                        drawCircle(
                            color = Color(0xFFE2E8FF).copy(alpha = twinkle),
                            radius = p.size * 0.95f,
                            center = Offset(sx, sy),
                        )
                    }
                }

                WeatherCondition.SNOW -> {
                    particles.take(52).forEach { p ->
                        val sy = ((p.yFraction + t * (0.045f + p.speed * 0.04f)) % 1.08f - 0.04f) * activeHeight
                        val sx = ((p.xFraction * w + sin(t * 1.05f + p.phase) * 24f) % w + w) % w
                        drawCircle(
                            color = Color(0xFFF1F5FF).copy(alpha = p.alpha * 0.85f),
                            radius = p.size * 1.45f,
                            center = Offset(sx, sy),
                        )
                    }
                }
            }

            // 3. In Style C (Nocturne Studio), seamlessly fade upper weather glow into OLED #0C0F16
            if (palette.isNightNocturne) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0x140C0F16),
                        0.55f to Color(0x880C0F16),
                        1.0f to palette.screenBase,
                        startY = 0f,
                        endY = activeHeight,
                    ),
                    size = Size(w, activeHeight),
                )
            }
        }
    }
}
