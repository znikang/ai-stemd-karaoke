package com.znikang.karaoke

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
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
    /** 輪播: the others in turn, every [ROTATE_S] s, crossfading. */
    AUTO("輪播"),
    GLOW("漸層流動"),
    ANIMALS("小動物"),
    PARTICLES("粒子"),
    STARS("星空"),
}

/**
 * The stage background: [theme] animated by the frame clock, pulsing with the
 * music's [level] (0..1). Only the draw phase runs per frame.
 */
/** 輪播: how long each theme stays, and the crossfade. */
private const val ROTATE_S = 45f
private const val FADE_S = 2f
private val ROTATION = listOf(BgTheme.GLOW, BgTheme.PARTICLES, BgTheme.STARS, BgTheme.ANIMALS)

/**
 * The stage background: [theme] animated by the frame clock, pulsing with the
 * music's [level] (0..1). Only the draw phase runs per frame.
 */
@Composable
fun Background(theme: BgTheme, level: Float, modifier: Modifier = Modifier, skip: Int = 0) {
    val needAnimals = theme == BgTheme.ANIMALS || theme == BgTheme.AUTO
    val animals = if (needAnimals) rememberAnimalImages() else AnimalImages(emptyList(), emptyList())
    val timeState = produceState(0f) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { value = (it - start) / 1e9f }
    }
    val time by timeState
    // 換背景: jump the rotation to the start of the crossfade into the next theme.
    var shift by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(skip) {
        if (skip == 0) return@LaunchedEffect
        val r = timeState.value + shift
        val inTheme = r - floor(r / ROTATE_S) * ROTATE_S
        if (inTheme < ROTATE_S - FADE_S) shift += (ROTATE_S - FADE_S) - inTheme
    }
    Canvas(modifier) {
        val t = time
        drawRect(Bg)
        if (theme != BgTheme.AUTO) {
            drawTheme(theme, t, level, animals)
            return@Canvas
        }
        val r = t + shift
        val n = floor(r / ROTATE_S).toInt()
        val inTheme = r - n * ROTATE_S
        val now = ROTATION[n % ROTATION.size]
        drawTheme(now, t, level, animals)
        // The last FADE_S seconds: the next one fades in over it.
        val fade = (inTheme - (ROTATE_S - FADE_S)) / FADE_S
        if (fade > 0f) {
            val next = ROTATION[(n + 1) % ROTATION.size]
            drawIntoCanvas { it.saveLayer(Rect(Offset.Zero, size), Paint().apply { alpha = fade.coerceIn(0f, 1f) }) }
            drawRect(Bg)
            drawTheme(next, t, level, animals)
            drawIntoCanvas { it.restore() }
        }
    }
}

private fun DrawScope.drawTheme(theme: BgTheme, t: Float, level: Float, animals: AnimalImages) {
    when (theme) {
        BgTheme.ANIMALS -> drawAnimals(t, level, animals)
        BgTheme.GLOW, BgTheme.AUTO -> drawGlow(t, level)
        BgTheme.PARTICLES -> drawParticles(t, level)
        BgTheme.STARS -> drawStars(t, level)
    }
}

/** Repeatable pseudo-random 0..1 for (seed, salt). */
internal fun rnd(seed: Int, salt: Int): Float {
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

/** A Noto Emoji animal (Google, Apache 2.0, third_party/noto-emoji): image facing left, cropped to the animal. */
private class Sprite(val id: Int, val height: Float)

/** Small, cute ones only, each with its size next to a cat (1.0). Cats come up twice as often. */
private val SPRITES = listOf(
    Sprite(R.drawable.animal_cat, 1.0f), Sprite(R.drawable.animal_black_cat, 1.0f),
    Sprite(R.drawable.animal_cat, 1.0f), Sprite(R.drawable.animal_black_cat, 1.0f),
    Sprite(R.drawable.animal_dog, 0.95f), Sprite(R.drawable.animal_poodle, 1.0f),
    Sprite(R.drawable.animal_rabbit, 0.85f), Sprite(R.drawable.animal_duck, 0.8f),
    Sprite(R.drawable.animal_chick, 0.55f), Sprite(R.drawable.animal_penguin, 0.9f),
    Sprite(R.drawable.animal_chipmunk, 0.65f), Sprite(R.drawable.animal_hedgehog, 0.6f),
    Sprite(R.drawable.animal_pig, 0.85f), Sprite(R.drawable.animal_sheep, 0.9f),
)

class AnimalImages(val images: List<ImageBitmap>, val heights: List<Float>)

@Composable
fun rememberAnimalImages(): AnimalImages =
    AnimalImages(SPRITES.map { ImageBitmap.imageResource(it.id) }, SPRITES.map { it.height })

/** A bright day: sky, sun, drifting clouds, green hills, the meadow the subtitles sit on. */
private fun DrawScope.daySky(t: Float) {
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(Color(0xFF7EC8F2), Color(0xFFBFE6FA), Color(0xFFE6F6FF)), endY = h * 0.62f))
    val sun = Offset(w * 0.84f, h * 0.17f)
    drawCircle(Color(0xFFFFF1A8).copy(alpha = 0.45f), min(w, h) * 0.13f, sun)
    drawCircle(Color(0xFFFFE066), min(w, h) * 0.075f, sun)
    for (i in 0 until 5) {
        val cw = w * (0.12f + 0.08f * rnd(i, 21))
        val x = ((rnd(i, 22) * (w + cw) + t * w * (0.006f + 0.006f * rnd(i, 23))) % (w + cw)) - cw / 2
        val y = h * (0.08f + 0.25f * rnd(i, 24))
        val c = Color.White.copy(alpha = 0.85f)
        drawOval(c, Offset(x - cw / 2, y - cw * 0.12f), Size(cw, cw * 0.28f))
        drawCircle(c, cw * 0.2f, Offset(x - cw * 0.12f, y - cw * 0.08f))
        drawCircle(c, cw * 0.15f, Offset(x + cw * 0.15f, y - cw * 0.05f))
    }
    hill(w, h, 0.5f, 0.05f, 0.9f, t * 0.004f, Color(0xFF8FD694))
    hill(w, h, 0.6f, 0.022f, 1.7f, 0f, Color(0xFF63BE73))
    drawRect(Color(0xFF3F8F55), Offset(0f, h * 0.625f), Size(w, h))
}

/**
 * Little animals crossing the meadow above the subtitles, one after another,
 * forever: they go in little hops (a step, land, a short rest), facing where
 * they go; the louder the music, the higher the hops.
 */
private fun DrawScope.drawAnimals(t: Float, level: Float, set: AnimalImages) {
    val w = size.width
    val h = size.height
    daySky(t)
    if (set.images.isEmpty()) return
    val ground = h * 0.6f
    val unit = min(w, h) * 0.12f                    // a cat's height
    val interval = 3.2f                              // a new animal every 3.2 s
    val first = floor((t - 60f) / interval).toInt()
    val last = floor(t / interval).toInt()
    for (k in first..last) {
        if (k < 0) continue
        val i = (rnd(k, 5) * set.images.size).toInt().coerceAtMost(set.images.size - 1)
        val img = set.images[i]
        val hgt = unit * set.heights[i] * (0.9f + 0.2f * rnd(k, 2))
        val wid = hgt * img.width / img.height
        val dir = if (rnd(k, 3) < 0.5f) 1f else -1f   // 1 = to the right
        // Hops: each takes [hopT] s, moving [stride] px; the last 30 % of it is a rest on the ground.
        val hopT = 0.42f + 0.18f * rnd(k, 6)
        val stride = wid * (0.22f + 0.1f * rnd(k, 1))
        val age = t - k * interval
        val n = floor(age / hopT)
        val p = age / hopT - n
        val move = if (p < 0.7f) smooth(p / 0.7f) else 1f
        val travelled = (n + move) * stride - wid
        if (travelled > w + wid) continue
        val cx = if (dir > 0) travelled else w - travelled
        val footY = ground + (rnd(k, 4) - 0.5f) * h * 0.035f
        val air = if (p < 0.7f) sin(PI.toFloat() * p / 0.7f) else 0f
        val lift = air * hgt * (0.08f + 0.22f * level)
        // Shadow on the grass, smaller while in the air.
        val sh = 1f - 0.4f * air
        drawOval(Color.Black.copy(alpha = 0.16f), Offset(cx - wid * 0.38f * sh, footY - hgt * 0.03f), Size(wid * 0.76f * sh, hgt * 0.06f))
        val pivot = Offset(cx, footY)
        // A little squash on landing.
        val squash = if (p >= 0.7f) 1f - 0.06f * sin(PI.toFloat() * (p - 0.7f) / 0.3f) else 1f
        scale(-dir, squash, pivot = pivot) {
            drawImage(
                img,
                dstOffset = IntOffset((cx - wid / 2).toInt(), (footY - hgt - lift).toInt()),
                dstSize = IntSize(wid.toInt(), hgt.toInt()),
                filterQuality = FilterQuality.Medium,
            )
        }
    }
}

private fun smooth(x: Float) = x * x * (3 - 2 * x)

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
