package com.ira.device

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** What IRA is doing, shown by the core's colour and motion (the same states as the laptop). */
enum class CoreState { IDLE, LISTENING, THINKING, SPEAKING, OFFLINE }

object CorePalette {
    fun of(state: CoreState): Color = when (state) {
        CoreState.IDLE -> Color(0xFF38E8FF)       // calm cyan
        CoreState.LISTENING -> Color(0xFF4DFFB0)  // green: I'm hearing you
        CoreState.THINKING -> Color(0xFFB58CFF)   // violet: working on it
        CoreState.SPEAKING -> Color(0xFFFFB347)   // amber: talking
        CoreState.OFFLINE -> Color(0xFFFF5C6C)    // red: brain unreachable
    }
}

/** Points spread evenly over a unit sphere (a Fibonacci lattice), the core's particle cloud. */
internal fun spherePoints(count: Int): List<FloatArray> {
    val golden = PI * (3 - sqrt(5.0))
    return List(count) { i ->
        val y = 1 - (i + 0.5) / count * 2
        val r = sqrt(1 - y * y)
        val theta = golden * i
        floatArrayOf((cos(theta) * r).toFloat(), y.toFloat(), (sin(theta) * r).toFloat())
    }
}

/**
 * IRA's AI core, a JARVIS / Ultron style energy core like the laptop's: a glowing particle sphere
 * that turns and breathes, orbiting rings, gyros and a circular voice waveform. [level] (0 to 1) is
 * the live sound level: the microphone while listening, IRA's voice while speaking.
 */
@Composable
fun IraCore(state: CoreState, level: Float, modifier: Modifier = Modifier) {
    val color by animateColorAsState(CorePalette.of(state), tween(500), label = "core colour")
    val points = remember { spherePoints(900) }
    var time by remember { mutableFloatStateOf(0f) }
    var smooth by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { now -> time = (now - start) / 1e9f }
    }
    // a synthetic voice while IRA speaks (the player gives no level), the real mic while listening
    val target = when (state) {
        CoreState.SPEAKING -> 0.35f + 0.3f * sin(time * 9f) * sin(time * 3.7f + 1f) + 0.15f * sin(time * 17f)
        CoreState.LISTENING -> level.coerceIn(0f, 1f)
        CoreState.THINKING -> 0.15f
        else -> 0.04f
    }.coerceIn(0f, 1f)
    smooth += (target - smooth) * 0.2f

    Canvas(modifier) {
        val c = center
        val radius = min(size.width, size.height) * 0.30f
        val speed = when (state) { CoreState.THINKING -> 2.4f; CoreState.SPEAKING -> 1.4f; CoreState.LISTENING -> 1.1f; else -> 0.5f }
        val breath = 1f + 0.03f * sin(time * 1.6f) + smooth * 0.12f

        // the glow behind everything
        drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.35f), color.copy(alpha = 0.08f), Color.Transparent), c, radius * 2.1f),
            radius * 2.1f, c)

        // the particle sphere, turning on two axes, nearer particles bigger and brighter
        val a = time * 0.35f * speed
        val tilt = 0.45f + 0.1f * sin(time * 0.3f)
        val ca = cos(a); val sa = sin(a); val ct = cos(tilt); val st = sin(tilt)
        for ((i, p) in points.withIndex()) {
            val ripple = 1f + smooth * 0.18f * sin(p[1] * 9f + time * 6f + i * 0.01f)
            val x0 = p[0] * ca - p[2] * sa
            val z0 = p[0] * sa + p[2] * ca
            val y = p[1] * ct - z0 * st
            val z = p[1] * st + z0 * ct
            val depth = (z + 1f) / 2f
            val r = radius * breath * ripple
            drawCircle(color.copy(alpha = 0.25f + 0.75f * depth), (0.9f + 1.9f * depth) * density * 0.75f,
                Offset(c.x + x0 * r, c.y + y * r), blendMode = BlendMode.Plus)
        }
        // the bright heart
        drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.9f), color.copy(alpha = 0.6f), Color.Transparent), c, radius * 0.42f),
            radius * 0.42f * breath, c)

        // orbiting rings and gyros
        ring(c, radius * 1.32f, color.copy(alpha = 0.55f), time * 25f * speed, 1.6f, dashes = 48)
        ring(c, radius * 1.50f, color.copy(alpha = 0.35f), -time * 14f * speed, 1.2f, dashes = 0, arcs = 3)
        gyro(c, radius * 1.15f, color.copy(alpha = 0.45f), time * 40f * speed, 0.32f)
        gyro(c, radius * 1.22f, color.copy(alpha = 0.3f), -time * 31f * speed + 60f, 0.55f)

        // the voice waveform around the core
        val wave = Path()
        val steps = 160
        val base = radius * 1.72f
        for (k in 0..steps) {
            val t = k / steps.toFloat() * 2f * PI.toFloat()
            val amp = radius * 0.16f * smooth * (0.6f + 0.4f * sin(t * 5f + time * 4f)) * sin(t * 12f + time * 10f)
            val rr = base + amp
            val pt = Offset(c.x + cos(t) * rr, c.y + sin(t) * rr)
            if (k == 0) wave.moveTo(pt.x, pt.y) else wave.lineTo(pt.x, pt.y)
        }
        drawPath(wave, color.copy(alpha = 0.35f + 0.6f * smooth), style = Stroke(1.6f * density))

        // readout ticks on the outer edge
        rotate(time * 6f, c) {
            for (k in 0 until 72) {
                val ang = k * 5f * PI.toFloat() / 180f
                val long = k % 6 == 0
                val r1 = radius * 1.92f
                val r2 = r1 + (if (long) 10f else 5f) * density
                drawLine(color.copy(alpha = if (long) 0.6f else 0.25f), Offset(c.x + cos(ang) * r1, c.y + sin(ang) * r1),
                    Offset(c.x + cos(ang) * r2, c.y + sin(ang) * r2), 1.2f * density)
            }
        }
    }
}

private fun DrawScope.ring(c: Offset, r: Float, color: Color, degrees: Float, width: Float, dashes: Int, arcs: Int = 0) {
    rotate(degrees, c) {
        val tl = Offset(c.x - r, c.y - r)
        val sz = Size(r * 2, r * 2)
        if (dashes > 0) {
            val sweep = 360f / dashes
            for (k in 0 until dashes) drawArc(color, k * sweep, sweep * 0.55f, false, tl, sz, style = Stroke(width * density))
        } else {
            val sweep = 360f / arcs
            for (k in 0 until arcs) drawArc(color, k * sweep, sweep * 0.6f, false, tl, sz, style = Stroke(width * density, cap = StrokeCap.Round))
        }
    }
}

/** A ring seen at an angle (an ellipse), turning: the gyroscope look. */
private fun DrawScope.gyro(c: Offset, r: Float, color: Color, degrees: Float, squash: Float) {
    rotate(degrees, c) {
        drawOval(color, Offset(c.x - r, c.y - r * squash), Size(r * 2, r * 2 * squash), style = Stroke(1.1f * density))
    }
}
