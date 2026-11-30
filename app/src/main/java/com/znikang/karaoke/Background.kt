package com.znikang.karaoke

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** 背景 themes, drawn live every frame (nothing rendered ahead, nothing stored). */
enum class BgTheme(val label: String) {
    ANIMALS("小動物"),
    GLOW("漸層流動"),
    PARTICLES("粒子"),
    STARS("星空"),
}

/**
 * The stage background: [theme] animated by the frame clock, pulsing with the
 * music's [level] (0..1). Only the draw phase runs per frame.
 */
@Composable
fun Background(theme: BgTheme, level: Float, modifier: Modifier = Modifier) {
    val time by produceState(0f) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { value = (it - start) / 1e9f }
    }
    Canvas(modifier) {
        val t = time
        drawRect(Bg)
        when (theme) {
            BgTheme.ANIMALS -> drawAnimals(t, level)
            BgTheme.GLOW -> drawGlow(t, level)
            BgTheme.PARTICLES -> drawParticles(t, level)
            BgTheme.STARS -> drawStars(t, level)
        }
    }
}

/** Repeatable pseudo-random 0..1 for (seed, salt). */
private fun rnd(seed: Int, salt: Int): Float {
    var x = seed * 374761393 + salt * 668265263
    x = (x xor (x ushr 13)) * 1274126177
    x = x xor (x ushr 16)
    return (x and 0xFFFFFF) / 16777216f
}

// ------------------------------------------------------------------ 漸層流動

private fun DrawScope.drawGlow(t: Float, level: Float) {
    val w = size.width
    val h = size.height
    val r = max(w, h)
    val a = t / 24f * 2 * PI
    val c1 = Offset(w * (0.3f + 0.2f * cos(a).toFloat()), h * (0.4f + 0.25f * sin(a).toFloat()))
    val c2 = Offset(w * (0.7f + 0.2f * cos(a + PI).toFloat()), h * (0.6f + 0.25f * sin(a * 2).toFloat()))
    val c3 = Offset(w * (0.5f + 0.3f * sin(a * 0.7).toFloat()), h * (0.2f + 0.15f * cos(a * 1.3).toFloat()))
    drawRect(Brush.radialGradient(listOf(Accent.copy(alpha = 0.25f + 0.45f * level), Color.Transparent), c1, r * (0.45f + 0.2f * level)))
    drawRect(Brush.radialGradient(listOf(Glow2.copy(alpha = 0.22f + 0.35f * level), Color.Transparent), c2, r * (0.45f + 0.15f * level)))
    drawRect(Brush.radialGradient(listOf(Color(0xFF8E5BFF).copy(alpha = 0.15f + 0.25f * level), Color.Transparent), c3, r * 0.35f))
}

// ------------------------------------------------------------------ 粒子

private fun DrawScope.drawParticles(t: Float, level: Float) {
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(Color(0xFF0B0D1A), Color(0xFF1A1030))))
    val colors = listOf(Accent, Glow2, Color(0xFFFFC93C), Color(0xFF3DDC84))
    for (i in 0 until 90) {
        val speed = 0.02f + 0.05f * rnd(i, 1)                     // screen heights per second, upwards
        val y = h * (1.1f - ((rnd(i, 2) + t * speed) % 1.2f))
        val x = w * rnd(i, 3) + sin(t * (0.3f + rnd(i, 4)) + i) * w * 0.02f
        val twinkle = 0.5f + 0.5f * sin(t * (1.5f + 2 * rnd(i, 5)) + i * 1.7f)
        val rad = min(w, h) * (0.004f + 0.01f * rnd(i, 6)) * (1f + level * 0.8f)
        val c = colors[i % colors.size]
        drawCircle(c.copy(alpha = (0.15f + 0.6f * twinkle) * (0.5f + 0.5f * level)), rad * 3, Offset(x, y))
        drawCircle(Color.White.copy(alpha = 0.4f + 0.5f * twinkle), rad, Offset(x, y))
    }
}

// ------------------------------------------------------------------ 星空

private fun DrawScope.drawStars(t: Float, level: Float) {
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(Color(0xFF050814), Color(0xFF101A3A), Color(0xFF1E1438))))
    for (i in 0 until 160) {
        val depth = 0.3f + 0.7f * rnd(i, 1)
        val x = ((rnd(i, 2) * w - t * w * 0.006f * depth) % w + w) % w
        val y = rnd(i, 3) * h * 0.9f
        val tw = 0.55f + 0.45f * sin(t * (0.8f + 2.5f * rnd(i, 4)) + i)
        val rad = min(w, h) * 0.0025f * depth * (1f + 0.6f * level)
        drawCircle(Color.White.copy(alpha = (0.3f + 0.7f * tw) * depth), rad, Offset(x, y))
    }
    // A shooting star every ~7 s.
    val k = floor(t / 7f).toInt()
    val p = t / 7f - k
    if (p < 0.18f) {
        val sx = w * (0.15f + 0.6f * rnd(k, 7))
        val sy = h * (0.05f + 0.3f * rnd(k, 8))
        val head = Offset(sx + w * 0.35f * (p / 0.18f), sy + h * 0.15f * (p / 0.18f))
        val tail = Offset(head.x - w * 0.08f, head.y - h * 0.035f)
        drawLine(Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.9f)), tail, head), tail, head,
            strokeWidth = min(w, h) * 0.004f, cap = StrokeCap.Round)
    }
    // A moon.
    val m = Offset(w * 0.82f, h * 0.18f)
    drawCircle(Color(0xFFFFF4D6).copy(alpha = 0.12f + 0.1f * level), min(w, h) * 0.16f, m)
    drawCircle(Color(0xFFFFF4D6), min(w, h) * 0.07f, m)
}

// ------------------------------------------------------------------ 小動物

private enum class Animal { CAT, DOG, RABBIT, DUCK, PENGUIN }

private val furs = listOf(
    Color(0xFFF2B880), Color(0xFFE8E2D6), Color(0xFF9C7A5B), Color(0xFFF5D76E), Color(0xFFBFC6D0), Color(0xFFE59A8C),
)

/**
 * Little animals walking across the screen, one after another, forever. They
 * walk on a meadow above the subtitles; the louder the music, the higher they bounce.
 */
private fun DrawScope.drawAnimals(t: Float, level: Float) {
    val w = size.width
    val h = size.height
    // Evening sky, two hills, the meadow (kept dark: the subtitles sit on it).
    drawRect(Brush.verticalGradient(listOf(Color(0xFF1B2A4A), Color(0xFF3E5C86), Color(0xFF6F7FA8)), endY = h * 0.6f))
    for (i in 0 until 24) {
        val x = rnd(i, 11) * w
        val y = rnd(i, 12) * h * 0.35f
        val tw = 0.5f + 0.5f * sin(t * (1f + rnd(i, 13)) + i)
        drawCircle(Color.White.copy(alpha = 0.25f + 0.5f * tw), min(w, h) * 0.003f, Offset(x, y))
    }
    hill(w, h, 0.52f, 0.05f, 0.9f, t * 0.01f, Color(0xFF2E5A47))
    val ground = h * 0.6f
    hill(w, h, 0.6f, 0.025f, 1.7f, 0f, Color(0xFF1F4433))
    drawRect(Color(0xFF16301F), Offset(0f, ground + h * 0.03f), Size(w, h))

    val unit = min(w, h) * 0.09f                    // animal size
    val interval = 2.2f                              // a new animal every 2.2 s
    val first = floor((t - 40f) / interval).toInt()
    val last = floor(t / interval).toInt()
    for (k in first..last) {
        if (k < 0) continue
        val born = k * interval
        val speed = w * (0.055f + 0.04f * rnd(k, 1))   // px per second
        val s = unit * (0.75f + 0.5f * rnd(k, 2))
        val dir = if (rnd(k, 3) < 0.5f) 1f else -1f
        val travelled = (t - born) * speed - 2 * s
        if (travelled > w + 2 * s) continue
        val x = if (dir > 0) travelled else w - travelled
        val y = ground + (rnd(k, 4) - 0.5f) * h * 0.04f
        val kind = Animal.entries[(rnd(k, 5) * Animal.entries.size).toInt().coerceAtMost(Animal.entries.size - 1)]
        val fur = furs[(rnd(k, 6) * furs.size).toInt().coerceAtMost(furs.size - 1)]
        val phase = (t - born) * (5f + 3f * rnd(k, 7)) + k
        val hop = s * level * 0.5f * abs(sin(phase * 0.5f + k))  // bounce with the music
        drawAnimal(kind, Offset(x, y - hop), s, phase, fur, dir)
    }
}

private fun DrawScope.hill(w: Float, h: Float, base: Float, amp: Float, waves: Float, shift: Float, c: Color) {
    val p = Path().apply {
        moveTo(0f, h)
        var x = 0f
        while (x <= w) {
            lineTo(x, h * (base + amp * sin((x / w * waves + shift) * 2 * PI).toFloat()))
            x += w / 60f
        }
        lineTo(w, h)
        close()
    }
    drawPath(p, c)
}

private val ink = Color(0xFF2B2B33)

/** One animal standing on [foot] (x, ground y), [s] = body length, facing [dir] (1 right, -1 left). */
private fun DrawScope.drawAnimal(kind: Animal, foot: Offset, s: Float, phase: Float, fur: Color, dir: Float) {
    scale(dir, 1f, pivot = foot) {
        translate(foot.x, foot.y) {
            when (kind) {
                Animal.CAT -> quadruped(s, phase, fur, ears = "pointy", tailUp = true)
                Animal.DOG -> quadruped(s, phase, fur, ears = "floppy", tailUp = false)
                Animal.RABBIT -> rabbit(s, phase, fur)
                Animal.DUCK -> duck(s, phase)
                Animal.PENGUIN -> penguin(s, phase)
            }
        }
    }
}

/** Cat / dog: an oval body on four swinging legs, a round head in front. Origin = ground under the body. */
private fun DrawScope.quadruped(s: Float, phase: Float, fur: Color, ears: String, tailUp: Boolean) {
    val leg = s * 0.32f
    val bodyY = -leg - s * 0.22f
    val stroke = s * 0.09f
    // legs: front pair and back pair swing opposite
    for ((i, lx) in listOf(-0.32f, -0.18f, 0.2f, 0.34f).withIndex()) {
        val sw = sin(phase + if (i % 2 == 0) 0f else PI.toFloat()) * 0.35f
        val top = Offset(lx * s, bodyY + s * 0.1f)
        drawLine(fur.darken(0.82f), top, Offset(top.x + sin(sw) * leg, -cos(sw) * 0f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
    // tail
    val wag = sin(phase * (if (tailUp) 1f else 2.5f)) * s * 0.08f
    val tailBase = Offset(-0.48f * s, bodyY)
    val tailTip = if (tailUp) Offset(-0.7f * s + wag, bodyY - 0.45f * s) else Offset(-0.75f * s, bodyY - 0.15f * s + wag)
    drawLine(fur.darken(0.85f), tailBase, tailTip, strokeWidth = stroke, cap = StrokeCap.Round)
    // body
    drawOval(fur, Offset(-0.55f * s, bodyY - 0.22f * s), Size(1.1f * s, 0.44f * s))
    // head
    val bob = sin(phase * 2) * s * 0.02f
    val head = Offset(0.55f * s, bodyY - 0.28f * s + bob)
    val hr = 0.26f * s
    if (ears == "pointy") {
        for (ex in listOf(-0.55f, 0.45f)) {
            val p = Path().apply {
                moveTo(head.x + ex * hr - 0.25f * hr, head.y - 0.6f * hr)
                lineTo(head.x + ex * hr + 0.05f * hr, head.y - 1.35f * hr)
                lineTo(head.x + ex * hr + 0.4f * hr, head.y - 0.65f * hr)
                close()
            }
            drawPath(p, fur.darken(0.9f))
        }
    }
    drawCircle(fur, hr, head)
    if (ears == "floppy") {
        drawOval(fur.darken(0.75f), Offset(head.x - 0.95f * hr, head.y - 0.7f * hr), Size(0.5f * hr, 1.1f * hr))
    }
    face(head, hr, snout = ears == "floppy")
}

private fun DrawScope.face(head: Offset, hr: Float, snout: Boolean) {
    drawCircle(ink, hr * 0.12f, Offset(head.x + 0.3f * hr, head.y - 0.15f * hr))
    drawCircle(ink, hr * 0.12f, Offset(head.x - 0.15f * hr, head.y - 0.15f * hr))
    drawCircle(Color(0xFFFF8FA3).copy(alpha = 0.6f), hr * 0.16f, Offset(head.x + 0.45f * hr, head.y + 0.25f * hr))
    if (snout) drawCircle(ink, hr * 0.13f, Offset(head.x + 0.85f * hr, head.y + 0.05f * hr))
    else drawCircle(Color(0xFFE5768A), hr * 0.08f, Offset(head.x + 0.75f * hr, head.y + 0.08f * hr))
}

/** Rabbit: hops along, long ears, a white puff tail. */
private fun DrawScope.rabbit(s: Float, phase: Float, fur: Color) {
    val jump = abs(sin(phase * 0.8f)) * s * 0.35f
    translate(0f, -jump) {
        val bodyY = -s * 0.42f
        drawCircle(Color.White, s * 0.12f, Offset(-0.45f * s, bodyY - 0.05f * s))
        drawOval(fur, Offset(-0.45f * s, bodyY - 0.25f * s), Size(0.85f * s, 0.5f * s))
        drawOval(fur.darken(0.9f), Offset(-0.25f * s, bodyY + 0.12f * s), Size(0.45f * s, 0.22f * s))
        val head = Offset(0.42f * s, bodyY - 0.3f * s)
        val hr = 0.22f * s
        for (ex in listOf(-0.35f, 0.15f)) {
            rotate(-10f + ex * 30f, Offset(head.x + ex * hr, head.y - hr)) {
                drawOval(fur, Offset(head.x + ex * hr - 0.22f * hr, head.y - 2.6f * hr), Size(0.5f * hr, 1.9f * hr))
                drawOval(Color(0xFFFFB3C1), Offset(head.x + ex * hr - 0.1f * hr, head.y - 2.35f * hr), Size(0.25f * hr, 1.4f * hr))
            }
        }
        drawCircle(fur, hr, head)
        face(head, hr, snout = false)
    }
}

/** Duck: waddles, orange beak and feet. */
private fun DrawScope.duck(s: Float, phase: Float) {
    val yellow = Color(0xFFFFD84D)
    val orange = Color(0xFFFF9F1C)
    val step = sin(phase)
    for ((i, fx) in listOf(-0.08f, 0.12f).withIndex()) {
        val lift = max(0f, if (i == 0) step else -step) * s * 0.08f
        drawOval(orange, Offset(fx * s - 0.06f * s, -0.06f * s - lift), Size(0.2f * s, 0.07f * s))
    }
    rotate(step * 8f, Offset(0f, -0.1f * s)) {
        drawOval(yellow, Offset(-0.4f * s, -0.62f * s), Size(0.75f * s, 0.52f * s))
        drawOval(yellow.darken(0.9f), Offset(-0.25f * s, -0.5f * s), Size(0.35f * s, 0.2f * s))
        val head = Offset(0.25f * s, -0.78f * s)
        val hr = 0.2f * s
        drawCircle(yellow, hr, head)
        val beak = Path().apply {
            moveTo(head.x + 0.7f * hr, head.y - 0.05f * hr)
            lineTo(head.x + 1.45f * hr, head.y + 0.15f * hr)
            lineTo(head.x + 0.7f * hr, head.y + 0.4f * hr)
            close()
        }
        drawPath(beak, orange)
        drawCircle(ink, hr * 0.13f, Offset(head.x + 0.3f * hr, head.y - 0.2f * hr))
    }
}

/** Penguin: upright, waddling, flippers out. */
private fun DrawScope.penguin(s: Float, phase: Float) {
    val black = Color(0xFF2A2F3A)
    val step = sin(phase)
    for ((i, fx) in listOf(-0.12f, 0.06f).withIndex()) {
        val lift = max(0f, if (i == 0) step else -step) * s * 0.06f
        drawOval(Color(0xFFFF9F1C), Offset(fx * s, -0.05f * s - lift), Size(0.16f * s, 0.06f * s))
    }
    rotate(step * 7f, Offset(0f, 0f)) {
        drawOval(black, Offset(-0.25f * s, -0.95f * s), Size(0.5f * s, 0.92f * s))
        drawOval(Color.White, Offset(-0.15f * s, -0.72f * s), Size(0.32f * s, 0.62f * s))
        val flap = step * 15f
        rotate(20f + flap, Offset(-0.22f * s, -0.6f * s)) { drawOval(black, Offset(-0.3f * s, -0.62f * s), Size(0.1f * s, 0.35f * s)) }
        rotate(-20f - flap, Offset(0.22f * s, -0.6f * s)) { drawOval(black, Offset(0.2f * s, -0.62f * s), Size(0.1f * s, 0.35f * s)) }
        drawCircle(Color.White, s * 0.05f, Offset(0.08f * s, -0.8f * s))
        drawCircle(ink, s * 0.03f, Offset(0.09f * s, -0.8f * s))
        val beak = Path().apply {
            moveTo(0.14f * s, -0.76f * s)
            lineTo(0.3f * s, -0.72f * s)
            lineTo(0.14f * s, -0.69f * s)
            close()
        }
        drawPath(beak, Color(0xFFFF9F1C))
    }
}

private fun Color.darken(f: Float) = Color(red * f, green * f, blue * f, alpha)
