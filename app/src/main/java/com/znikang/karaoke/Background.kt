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
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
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
    val animals = if (theme == BgTheme.ANIMALS) rememberAnimalImages() else emptyList()
    val time by produceState(0f) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { value = (it - start) / 1e9f }
    }
    Canvas(modifier) {
        val t = time
        drawRect(Bg)
        when (theme) {
            BgTheme.ANIMALS -> drawAnimals(t, level, animals)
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

/**
 * Noto Emoji animals (Google, Apache 2.0, third_party/noto-emoji), all drawn
 * facing left. Cats come up twice as often.
 */
private val ANIMAL_IMAGES = listOf(
    R.drawable.animal_cat, R.drawable.animal_black_cat, R.drawable.animal_cat, R.drawable.animal_black_cat,
    R.drawable.animal_dog, R.drawable.animal_poodle, R.drawable.animal_rabbit, R.drawable.animal_duck,
    R.drawable.animal_penguin, R.drawable.animal_chipmunk, R.drawable.animal_hedgehog, R.drawable.animal_pig,
    R.drawable.animal_sheep, R.drawable.animal_turtle, R.drawable.animal_rooster, R.drawable.animal_horse,
    R.drawable.animal_elephant, R.drawable.animal_giraffe,
)

@Composable
fun rememberAnimalImages(): List<ImageBitmap> = ANIMAL_IMAGES.map { ImageBitmap.imageResource(it) }

/**
 * Little animals walking across the screen, one after another, forever. They
 * walk on a meadow above the subtitles, bobbing and swaying; the louder the
 * music, the higher they bounce.
 */
private fun DrawScope.drawAnimals(t: Float, level: Float, images: List<ImageBitmap>) {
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
    if (images.isEmpty()) return

    val unit = min(w, h) * 0.16f                    // image size
    val interval = 2.4f                              // a new animal every 2.4 s
    val first = floor((t - 40f) / interval).toInt()
    val last = floor(t / interval).toInt()
    for (k in first..last) {
        if (k < 0) continue
        val born = k * interval
        val speed = w * (0.05f + 0.035f * rnd(k, 1))   // px per second
        val s = unit * (0.75f + 0.45f * rnd(k, 2))
        val dir = if (rnd(k, 3) < 0.5f) 1f else -1f   // 1 = to the right
        val travelled = (t - born) * speed - s
        if (travelled > w + s) continue
        val cx = if (dir > 0) travelled else w - travelled
        val footY = ground + (rnd(k, 4) - 0.5f) * h * 0.04f
        val img = images[(rnd(k, 5) * images.size).toInt().coerceAtMost(images.size - 1)]
        val phase = (t - born) * (6f + 3f * rnd(k, 7)) + k
        // Walking: a small bob each step, a little sway; music: a bigger hop.
        val bob = s * 0.05f * abs(sin(phase))
        val hop = s * level * 0.35f * abs(sin(phase * 0.5f + k))
        val sway = sin(phase) * 4f
        val left = cx - s / 2
        val top = footY - s - bob - hop
        val pivot = Offset(cx, footY - bob - hop)
        rotate(sway, pivot) {
            // The images face left: flip the ones walking right.
            scale(-dir, 1f, pivot = pivot) {
                drawImage(
                    img,
                    dstOffset = IntOffset(left.toInt(), top.toInt()),
                    dstSize = IntSize(s.toInt(), s.toInt()),
                    filterQuality = FilterQuality.Medium,
                )
            }
        }
        // Shadow on the grass.
        drawOval(Color.Black.copy(alpha = 0.18f), Offset(cx - s * 0.32f, footY - s * 0.035f), Size(s * 0.64f, s * 0.07f))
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
