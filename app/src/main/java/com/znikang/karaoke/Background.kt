package com.znikang.karaoke

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import com.airbnb.lottie.LottieCompositionFactory
import com.airbnb.lottie.LottieDrawable
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** 背景 themes, drawn live every frame (nothing rendered ahead, nothing stored). */
enum class BgTheme(val label: String) {
    /** 輪播: the others in turn — at the song's section changes, else every [ROTATE_S] s. */
    AUTO("輪播"),
    GLOW("漸層流動"),
    ANIMALS("小動物"),
    PARTICLES("粒子"),
    STARS("星空"),
    FIRE("火焰"),
}

/** 輪播 without a song (or without beats): how long each theme stays, and the crossfade. */
private const val ROTATE_S = 45f
private const val FADE_S = 2f
/** 輪播 at a section change (or 換背景 while a song plays): a quick crossfade and a flash. */
private const val SWITCH_FADE_S = 0.6f
private val ROTATION = listOf(BgTheme.GLOW, BgTheme.PARTICLES, BgTheme.FIRE, BgTheme.STARS, BgTheme.ANIMALS)

/** The song as the background follows it: its music map, where it is, and how much to move (隨音樂, 0..1). */
class MusicInput(val map: MusicMap, val position: Float, val playing: Boolean, val tempo: Float, val amount: Float)

/** Play position between the engine polls (~30 Hz): last polled position + time since, at the 速度. */
private class Anchor { var pos = 0f; var at = 0L; var playing = false }

/**
 * The stage background: [theme] animated by the frame clock. With [music]
 * (a song with a music map, 隨音樂 on) it pulses on the beats, glows with
 * the drums / bass / other / vocals, flashes on drum hits, and 輪播 changes
 * theme where the song changes section. Otherwise it pulses with the output
 * [level] (0..1). Only the draw phase runs per frame.
 */
@Composable
fun Background(theme: BgTheme, level: Float, modifier: Modifier = Modifier, skip: Int = 0, music: MusicInput? = null) {
    val needAnimals = theme == BgTheme.ANIMALS || theme == BgTheme.AUTO
    val animals = if (needAnimals) rememberAnimalImages() else AnimalImages(emptyList(), emptyList())
    // Seconds since the first frame (never negative: rotation indices come from it).
    val timeState = produceState(0f) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { value = (it - start) / 1e9f }
    }
    val time by timeState
    val anchor = remember { Anchor() }
    SideEffect {
        if (music != null && (music.position != anchor.pos || music.playing != anchor.playing)) {
            anchor.pos = music.position
            anchor.playing = music.playing
            anchor.at = System.nanoTime()
        }
    }
    // Paused: the music stops moving the picture (gently).
    val live by animateFloatAsState(if (music?.playing == true) 1f else 0f, tween(700), label = "live")
    val songMode = music != null && music.map.hasBeats
    val songModeNow by rememberUpdatedState(songMode)
    // 換背景: no song: jump the timed rotation to the crossfade; with a song: one theme on, from now.
    var shift by remember { mutableFloatStateOf(0f) }
    var offset by remember { mutableIntStateOf(0) }
    var manualAt by remember { mutableFloatStateOf(-1e6f) }
    LaunchedEffect(skip) {
        if (skip == 0) return@LaunchedEffect
        val t = timeState.value
        if (songModeNow) {
            offset++
            manualAt = t
        } else {
            val r = t + shift
            val inTheme = r - floor(r / ROTATE_S) * ROTATE_S
            if (inTheme < ROTATE_S - FADE_S) shift += (ROTATE_S - FADE_S) - inTheme
        }
    }
    Canvas(modifier) {
        val t = time
        val m = music
        val p = if (m == null) Pulse.fromLevel(level) else {
            val pos = if (m.playing) anchor.pos + ((System.nanoTime() - anchor.at) / 1e9f).coerceIn(0f, 0.25f) * m.tempo else anchor.pos
            blend(m.map.pulse(pos, live * m.amount), level)
        }
        drawRect(Bg)
        var flash = 0f
        if (theme != BgTheme.AUTO) {
            drawTheme(theme, t, p, animals)
        } else if (songMode) {
            val n = p.section + offset
            val since = min(p.sinceSwitch, t - manualAt)
            val now = ROTATION[Math.floorMod(n, ROTATION.size)]
            if (since < SWITCH_FADE_S) {
                drawTheme(ROTATION[Math.floorMod(n - 1, ROTATION.size)], t, p, animals)
                layer(since / SWITCH_FADE_S) { drawTheme(now, t, p, animals) }
            } else {
                drawTheme(now, t, p, animals)
            }
            flash = 0.22f * (1f - since / 0.5f).coerceIn(0f, 1f) * max(p.amount, 0.4f)
        } else {
            val r = t + shift
            val n = floor(r / ROTATE_S).toInt()
            val inTheme = r - n * ROTATE_S
            drawTheme(ROTATION[Math.floorMod(n, ROTATION.size)], t, p, animals)
            // The last FADE_S seconds: the next one fades in over it.
            val fade = (inTheme - (ROTATE_S - FADE_S)) / FADE_S
            if (fade > 0f) layer(fade) { drawTheme(ROTATION[Math.floorMod(n + 1, ROTATION.size)], t, p, animals) }
        }
        // Drum hits (and bar starts) light the stage a little; soft on purpose.
        val shown = if (theme == BgTheme.AUTO && songMode) ROTATION[Math.floorMod(p.section + offset, ROTATION.size)] else theme
        val soft = if (shown == BgTheme.ANIMALS) 0.4f else 1f
        flash += p.amount * soft * (0.09f * p.hit + if (p.downbeat) 0.05f * p.beatPulse else 0f)
        if (flash > 0.004f) {
            val c = Offset(size.width / 2, size.height * 0.45f)
            drawRect(Brush.radialGradient(listOf(Color.White.copy(alpha = flash.coerceAtMost(0.3f)), Color.Transparent), c, max(size.width, size.height) * 0.75f))
        }
    }
}

/** The map's levels while playing, sliding back to the output peak when paused or 隨音樂 is low. */
private fun blend(p: Pulse, level: Float): Pulse {
    val a = p.amount
    fun mix(x: Float, fallback: Float) = fallback + (x - fallback) * a
    return p.copy(
        drums = mix(p.drums, level), bass = mix(p.bass, level), other = mix(p.other, level),
        vocals = mix(p.vocals, level * 0.5f), hit = p.hit * a, beatPulse = p.beatPulse * a,
    )
}

/** Draws [block] on its own layer at [alpha] (crossfades). */
private fun DrawScope.layer(alpha: Float, block: DrawScope.() -> Unit) {
    drawIntoCanvas { it.saveLayer(Rect(Offset.Zero, size), Paint().apply { this.alpha = alpha.coerceIn(0f, 1f) }) }
    drawRect(Bg)
    block()
    drawIntoCanvas { it.restore() }
}

private fun DrawScope.drawTheme(theme: BgTheme, t: Float, p: Pulse, animals: AnimalImages) {
    if (theme == BgTheme.ANIMALS) {
        drawAnimals(t, p, animals)
        return
    }
    // The whole picture breathes in a little on each beat.
    scale(1f + 0.025f * p.beatPulse, Offset(size.width / 2, size.height / 2)) {
        when (theme) {
            BgTheme.GLOW, BgTheme.AUTO, BgTheme.ANIMALS -> drawGlow(t, p)
            BgTheme.PARTICLES -> drawParticles(t, p)
            BgTheme.STARS -> drawStars(t, p)
            BgTheme.FIRE -> drawFire(t, p)
        }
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

/** Glow colours; with beats they move on every 4 bars. */
private val PALETTES = listOf(
    listOf(Accent, Glow2, Color(0xFF8E5BFF)),
    listOf(Color(0xFFFFB13C), Color(0xFFFF4F8B), Color(0xFFFFE066)),
    listOf(Color(0xFF2EE6C5), Color(0xFF5B8CFF), Color(0xFFB45BFF)),
)

private fun palette(p: Pulse): List<Color> {
    if (!p.hasBeats || p.amount <= 0f) return PALETTES[0]
    val phrase = Math.floorDiv(p.bar, 4)
    val now = PALETTES[Math.floorMod(phrase, PALETTES.size)]
    val prev = PALETTES[Math.floorMod(phrase - 1, PALETTES.size)]
    // Over the first beat of the phrase.
    val f = if (Math.floorMod(p.bar, 4) == 0 && p.downbeat) p.beatFrac else 1f
    return List(3) { lerp(prev[it], now[it], f) }
}

private fun DrawScope.drawGlow(t: Float, p: Pulse) {
    val w = size.width
    val h = size.height
    val r = max(w, h)
    val a = t / 24f * 2 * PI
    val (k1, k2, k3) = palette(p)
    val c1 = Offset(w * (0.3f + 0.2f * cos(a).toFloat()), h * (0.4f + 0.25f * sin(a).toFloat()))
    val c2 = Offset(w * (0.7f + 0.2f * cos(a + PI).toFloat()), h * (0.6f + 0.25f * sin(a * 2).toFloat()))
    val c3 = Offset(w * (0.5f + 0.3f * sin(a * 0.7).toFloat()), h * (0.2f + 0.15f * cos(a * 1.3).toFloat()))
    // Bass: the big one swells. Other (keys, guitars, pads): the second. Vocals: the third.
    drawRect(Brush.radialGradient(listOf(k1.copy(alpha = 0.22f + 0.45f * p.bass), Color.Transparent), c1, r * (0.42f + 0.22f * p.bass + 0.05f * p.beatPulse)))
    drawRect(Brush.radialGradient(listOf(k2.copy(alpha = 0.2f + 0.38f * p.other), Color.Transparent), c2, r * (0.42f + 0.16f * p.other)))
    drawRect(Brush.radialGradient(listOf(k3.copy(alpha = 0.12f + 0.35f * p.vocals), Color.Transparent), c3, r * (0.3f + 0.12f * p.vocals)))
}

// ------------------------------------------------------------------ 粒子

private fun DrawScope.drawParticles(t: Float, p: Pulse) {
    val w = size.width
    val h = size.height
    val center = Offset(w / 2, h / 2)
    drawRect(Brush.verticalGradient(listOf(Color(0xFF0B0D1A), Color(0xFF1A1030))))
    // A ring from the middle on each bar start.
    if (p.downbeat && p.beatPulse > 0.02f) {
        val rr = max(w, h) * (0.05f + 0.6f * p.beatFrac)
        drawCircle(Color.White.copy(alpha = 0.22f * p.beatPulse), rr, center, style = Stroke(width = min(w, h) * 0.006f))
    }
    val colors = listOf(Accent, Glow2, Color(0xFFFFC93C), Color(0xFF3DDC84))
    val burst = 0.07f * p.beatPulse + 0.04f * p.hit   // pushed out from the middle on the beat
    for (i in 0 until 90) {
        val speed = 0.02f + 0.05f * rnd(i, 1)                     // screen heights per second, upwards
        var y = h * (1.1f - ((rnd(i, 2) + t * speed) % 1.2f))
        var x = w * rnd(i, 3) + sin(t * (0.3f + rnd(i, 4)) + i) * w * 0.02f
        x += (x - center.x) * burst
        y += (y - center.y) * burst
        val twinkle = 0.5f + 0.5f * sin(t * (1.5f + 2 * rnd(i, 5)) + i * 1.7f)
        val rad = min(w, h) * (0.004f + 0.01f * rnd(i, 6)) * (1f + p.bass * 0.8f)
        val c = colors[i % colors.size]
        drawCircle(c.copy(alpha = ((0.15f + 0.6f * twinkle) * (0.5f + 0.5f * p.other)).coerceAtMost(1f)), rad * 3, Offset(x, y))
        drawCircle(Color.White.copy(alpha = 0.4f + 0.5f * twinkle), rad, Offset(x, y))
    }
}

// ------------------------------------------------------------------ 火焰

/** Flame layers, outside in: colour at the base, how big next to the outer layer. */
private val FLAME_LAYERS = listOf(
    Color(0xFFC62828) to 1f,
    Color(0xFFFF6D00) to 0.8f,
    Color(0xFFFFB300) to 0.58f,
    Color(0xFFFFF3B0) to 0.34f,
)
private const val TONGUES = 9

/** Smooth flicker -1..1 (a few sines, so it never repeats visibly). */
private fun flicker(t: Float, seed: Int): Float {
    val a = rnd(seed, 11) * 6.28f
    return (0.5f * sin(t * (5.1f + rnd(seed, 12) * 2f) + a) +
        0.3f * sin(t * (8.7f + rnd(seed, 13) * 3f) + a * 1.7f) +
        0.2f * sin(t * (13.3f + rnd(seed, 14) * 4f) + a * 2.3f))
}

/**
 * A fire burning along the bottom: the flames jump on each beat (higher on the
 * bar start, some tongues more than others on a hard drum hit), glow with the
 * bass, and throw sparks up on the hits.
 */
private fun DrawScope.drawFire(t: Float, p: Pulse) {
    val w = size.width
    val h = size.height
    val cx = w / 2
    val base = h * 1.02f
    val fireW = w * 0.95f
    val tall = min(h * 0.42f, w * 0.9f)
    val beat = floor(p.phase).toInt()
    val jump = p.beatPulse * (if (p.downbeat) 0.55f else 0.38f)
    val heat = (0.35f + 0.4f * p.bass + 0.25f * p.drums).coerceAtMost(1f)

    // Night and the warm light the fire throws on it.
    drawRect(Brush.verticalGradient(listOf(Color(0xFF07040A), Color(0xFF1C0806), Color(0xFF3A0E05))))
    drawRect(
        Brush.radialGradient(
            listOf(Color(0xFFFF5A1F).copy(alpha = 0.18f + 0.35f * heat + 0.15f * p.beatPulse), Color.Transparent),
            Offset(cx, base), max(w, h) * (0.55f + 0.12f * p.bass + 0.06f * p.beatPulse),
        ),
        blendMode = BlendMode.Plus,
    )

    // The flames: the same tongues in each layer, smaller and brighter inwards.
    val path = Path()
    for ((layer, lc) in FLAME_LAYERS.withIndex()) {
        val (color, k) = lc
        for (i in 0 until TONGUES) {
            val u = (i + 0.5f) / TONGUES                            // 0..1 across
            val edge = sin(u * PI.toFloat())                        // lower at the sides
            val x = cx + (u - 0.5f) * fireW * (0.55f + 0.45f * k) + flicker(t * 0.3f, i * 7 + 3) * w * 0.01f
            val kick = if (rnd(i, beat) < 0.25f + 0.5f * p.hit) 1f + 0.6f * p.hit else 1f
            val f = flicker(t, i * 31 + layer * 5)
            val tongue = tall * (0.45f + 0.55f * edge) * (0.55f + 0.45f * rnd(i, 21)) * k *
                (1f + 0.12f * f + jump * kick + 0.15f * p.drums)
            val hw = fireW / TONGUES * (0.95f + 0.4f * rnd(i, 22)) * (0.6f + 0.4f * k)
            val sway = (flicker(t * 0.7f, i * 13 + layer) * 0.55f + 0.25f * f) * hw
            val tip = Offset(x + sway, base - tongue)
            path.reset()
            path.moveTo(x - hw, base)
            path.cubicTo(x - hw, base - tongue * 0.35f, x - hw * 0.45f + sway * 0.5f, base - tongue * 0.72f, tip.x, tip.y)
            path.cubicTo(x + hw * 0.45f + sway * 0.5f, base - tongue * 0.72f, x + hw, base - tongue * 0.35f, x + hw, base)
            path.close()
            val a = (0.55f + 0.35f * heat).coerceAtMost(0.95f)
            drawPath(
                path,
                Brush.verticalGradient(listOf(color.copy(alpha = 0f), color.copy(alpha = a), color.copy(alpha = a)), tip.y, base),
                blendMode = BlendMode.Plus,
            )
        }
    }

    // Sparks rising; more and brighter on the hits.
    val sparks = 46
    for (i in 0 until sparks) {
        val life = 1.8f + 1.6f * rnd(i, 31)
        val ph = ((t / life + rnd(i, 32)) % 1f)
        val x = cx + (rnd(i, 33) - 0.5f) * fireW * 0.8f + sin(t * (1.5f + rnd(i, 34) * 2f) + i) * w * 0.035f * (0.3f + ph)
        val y = base - tall * 0.2f - ph * h * (0.55f + 0.35f * rnd(i, 35))
        val lit = (1f - ph) * (0.35f + 0.4f * p.drums + 0.6f * p.hit + 0.3f * p.beatPulse)
        if (lit < 0.02f) continue
        val rad = min(w, h) * (0.003f + 0.004f * rnd(i, 36))
        val c = if (rnd(i, 37) < 0.5f) Color(0xFFFFC14D) else Color(0xFFFF7A2E)
        drawCircle(c.copy(alpha = (lit * 0.45f).coerceAtMost(1f)), rad * 3.5f, Offset(x, y), blendMode = BlendMode.Plus)
        drawCircle(Color(0xFFFFF4D0).copy(alpha = lit.coerceAtMost(1f)), rad, Offset(x, y), blendMode = BlendMode.Plus)
    }
}

// ------------------------------------------------------------------ 星空

private fun DrawScope.drawStars(t: Float, p: Pulse) {
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(Color(0xFF050814), Color(0xFF101A3A), Color(0xFF1E1438))))
    val beat = floor(p.phase).toInt()
    for (i in 0 until 160) {
        val depth = 0.3f + 0.7f * rnd(i, 1)
        val x = ((rnd(i, 2) * w - t * w * 0.006f * depth) % w + w) % w
        val y = rnd(i, 3) * h * 0.9f
        val tw = 0.55f + 0.45f * sin(t * (0.8f + 2.5f * rnd(i, 4)) + i)
        val rad = min(w, h) * 0.0025f * depth * (1f + 0.6f * p.other)
        drawCircle(Color.White.copy(alpha = (0.3f + 0.7f * tw) * depth), rad, Offset(x, y))
        // On each beat a few stars flare (more when the drums are loud).
        if (p.beatPulse > 0.02f && rnd(i, beat) < 0.05f + 0.1f * p.drums) {
            drawCircle(Color.White.copy(alpha = 0.35f * p.beatPulse), rad * 5, Offset(x, y))
        }
    }
    // A shooting star: every 4 bars on the bar start with a song, else every ~7 s.
    val k: Int
    val q: Float
    if (p.hasBeats && p.amount > 0.3f) {
        // Across the sky over the first 2 beats of every 4th bar.
        k = Math.floorDiv(p.bar, 4)
        val into = Math.floorMod(p.bar, 4) * 4 + p.beatInBar + p.beatFrac
        q = into / 2f * 0.18f
    } else {
        k = floor(t / 7f).toInt()
        q = t / 7f - k
    }
    if (q < 0.18f) {
        val sx = w * (0.15f + 0.6f * rnd(k, 7))
        val sy = h * (0.05f + 0.3f * rnd(k, 8))
        val head = Offset(sx + w * 0.35f * (q / 0.18f), sy + h * 0.15f * (q / 0.18f))
        val tail = Offset(head.x - w * 0.08f, head.y - h * 0.035f)
        drawLine(Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.9f)), tail, head), tail, head,
            strokeWidth = min(w, h) * 0.004f, cap = StrokeCap.Round)
    }
    // A moon, its halo with the bass.
    val m = Offset(w * 0.82f, h * 0.18f)
    drawCircle(Color(0xFFFFF4D6).copy(alpha = 0.1f + 0.15f * p.bass), min(w, h) * (0.14f + 0.04f * p.bass), m)
    drawCircle(Color(0xFFFFF4D6), min(w, h) * 0.07f, m)
}

// ------------------------------------------------------------------ 小動物

/** A Noto Emoji animal (Google, Apache 2.0, third_party/noto-emoji): image facing left, cropped to the animal. */
private class Sprite(val id: Int, val height: Float)

/** Small, cute ones only, each with its size next to a cat (1.0). (The orange cat walks: res/raw/cat_walk.json.) */
private val SPRITES = listOf(
    Sprite(R.drawable.animal_black_cat, 1.0f),
    Sprite(R.drawable.animal_dog, 0.95f), Sprite(R.drawable.animal_poodle, 1.0f),
    Sprite(R.drawable.animal_rabbit, 0.85f), Sprite(R.drawable.animal_duck, 0.8f),
    Sprite(R.drawable.animal_chick, 0.55f), Sprite(R.drawable.animal_penguin, 0.9f),
    Sprite(R.drawable.animal_chipmunk, 0.65f), Sprite(R.drawable.animal_hedgehog, 0.6f),
    Sprite(R.drawable.animal_pig, 0.85f), Sprite(R.drawable.animal_sheep, 0.9f),
)

class AnimalImages(
    val images: List<ImageBitmap>,
    val heights: List<Float>,
    val walkers: List<Pair<LottieDrawable, LottieFrame>> = emptyList(),
    val dancer: LottieDrawable? = null,
)

@Composable
fun rememberAnimalImages(): AnimalImages {
    val context = LocalContext.current
    fun load(id: Int) = runCatching { LottieCompositionFactory.fromRawResSync(context, id).value }.getOrNull()
        ?.let { LottieDrawable().apply { composition = it } }
    val walkers = remember {
        listOfNotNull(load(R.raw.cat_walk)?.let { it to WALKER }, load(R.raw.cat_walk_black)?.let { it to BLACK_WALKER })
    }
    val dancer = remember { load(R.raw.cat_dance) }
    return AnimalImages(SPRITES.map { ImageBitmap.imageResource(it.id) }, SPRITES.map { it.height }, walkers, dancer)
}

/**
 * Where a Lottie character is in its picture: [height] ear tips to paws, its
 * middle [cx] and [width], where the paws stand ([foot]); for walkers how far
 * a planted paw goes back over one loop ([travel], so they don't slide), and
 * how long a loop is: [beats] with a song, [seconds] without.
 */
class LottieFrame(
    val compWidth: Float,  // the file's "w": Lottie scales the whole picture by the screen density when it loads
    val height: Float, val cx: Float, val foot: Float,
    val width: Float = 0f, val travel: Float = 0f, val beats: Float = 4f, val seconds: Float = 2f,
)

/** res/raw/cat_walk.json (tools/lottie/cat_walk.py): facing right, 48 frames = 4 steps. */
private val WALKER = LottieFrame(200f, 119f, 104f, 149f, width = 162f, travel = 127f)

/** res/raw/cat_walk_black.json (third_party/lottie): facing right, 60 frames = 4 steps, a planted paw goes back 8.7 px a frame. */
private val BLACK_WALKER = LottieFrame(1070f, 424f, 552f, 648f, width = 869f, travel = 522f, seconds = 2.4f)

/** res/raw/cat_dance.json (tools/lottie/cat_dance.py): facing us, 96 frames = 4 beats (one bar). */
private val DANCER = LottieFrame(200f, 151f, 100f, 179f)

/** A Lottie character at [progress] of its loop, paws at ([cx], [footY]), [height] tall, facing [dir] (1 = as drawn). */
private fun DrawScope.drawLottie(d: LottieDrawable, f: LottieFrame, progress: Float, cx: Float, footY: Float, height: Float, dir: Float) {
    val comp = d.composition ?: return
    // comp.bounds (and every point inside) is in file units × screen density.
    val dp = comp.bounds.width() / f.compWidth
    val s = height / f.height / dp
    d.progress = progress
    d.setBounds(0, 0, comp.bounds.width(), comp.bounds.height())
    drawIntoCanvas { c ->
        val nc = c.nativeCanvas
        nc.save()
        nc.translate(cx, footY)
        nc.scale(s * dir, s)
        nc.translate(-f.cx * dp, -f.foot * dp)
        d.draw(nc)
        nc.restore()
    }
}

/** A bright day: sky, sun, drifting clouds, green hills, the meadow the subtitles sit on. */

/** A bright day: sky, sun (its glow with the bass), drifting clouds, green hills, the meadow the subtitles sit on. */
private fun DrawScope.daySky(t: Float, p: Pulse) {
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(Color(0xFF7EC8F2), Color(0xFFBFE6FA), Color(0xFFE6F6FF)), endY = h * 0.62f))
    val sun = Offset(w * 0.84f, h * 0.17f)
    drawCircle(Color(0xFFFFF1A8).copy(alpha = 0.35f + 0.3f * p.bass), min(w, h) * (0.12f + 0.04f * p.bass), sun)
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
 * Little animals crossing the meadow above the subtitles, one after another:
 * they go in little hops (a step, land, a short rest), facing where they go.
 * With a song they hop to it — landing on every beat (every other beat when
 * it is fast), a new one every 2 bars, higher when the drums are loud, and
 * standing still while it is paused. Without one, on their own clock.
 */
private fun DrawScope.drawAnimals(t: Float, p: Pulse, set: AnimalImages) {
    val w = size.width
    val h = size.height
    daySky(t, p)
    if (set.images.isEmpty()) return
    val ground = h * 0.6f
    val unit = min(w, h) * 0.12f                    // a cat's height
    val onBeat = p.hasBeats
    // Clock: beats (with a song) or seconds.
    val clock: Double = if (onBeat) p.phase else t.toDouble()
    val interval = if (onBeat) 8.0 else 3.2          // a new animal every 8 beats / 3.2 s
    val perHop = if (p.period < 0.4f) 2.0 else 1.0   // beats per hop
    // The dancing cat on the left of the meadow: one loop a bar, from its first beat (120 BPM without a song).
    set.dancer?.let { d ->
        val inBar = if (onBeat) (p.beatInBar + p.beatFrac) / 4f else (t / 2f) % 1f
        drawLottie(d, DANCER, inBar.coerceIn(0f, 1f), w * 0.15f, ground + h * 0.02f, unit * 1.45f, 1f)
    }
    val first = floor((clock - (if (onBeat) 260.0 else 60.0)) / interval).toInt()
    val last = floor(clock / interval).toInt()
    for (k in first..last) {
        if (set.walkers.isNotEmpty() && rnd(k, 9) < 0.35f) {
            // A walking cat: a step on every beat (a loop = 4 beats), else at its own pace; moves as far as its paws push.
            val (d, f) = set.walkers[(rnd(k, 10) * set.walkers.size).toInt().coerceIn(0, set.walkers.size - 1)]
            val hgt = unit * (if (f === BLACK_WALKER) 0.85f else 1f) * (0.95f + 0.15f * rnd(k, 2))
            val sc = hgt / f.height
            val wid = f.width * sc
            val dir = if (rnd(k, 3) < 0.5f) 1f else -1f
            val age = clock - k * interval
            if (age < 0) continue
            val loops = if (onBeat) age / f.beats else age / f.seconds
            val travelled = (loops * f.travel * sc).toFloat() - wid / 2
            if (travelled > w + wid / 2) continue
            val cx = if (dir > 0) travelled else w - travelled
            val footY = ground + (rnd(k, 4) - 0.5f) * h * 0.035f
            val loop = (loops + rnd(k, 8)).let { (it - floor(it)).toFloat() }
            drawLottie(d, f, loop, cx, footY, hgt, dir)
            continue
        }
        val i = (rnd(k, 5) * set.images.size).toInt().coerceIn(0, set.images.size - 1)
        val img = set.images[i]
        val hgt = unit * set.heights[i] * (0.9f + 0.2f * rnd(k, 2))
        val wid = hgt * img.width / img.height
        val dir = if (rnd(k, 3) < 0.5f) 1f else -1f   // 1 = to the right
        val stride = wid * (0.22f + 0.1f * rnd(k, 1))
        val age = clock - k * interval
        if (age < 0) continue
        // u counts hops; the airborne 70 % of each ends exactly on the beat, then a short rest.
        val u = if (onBeat) age / perHop + 0.7 else age / (0.42 + 0.18 * rnd(k, 6))
        val n = floor(u)
        val q = (u - n).toFloat()
        val move = if (q < 0.7f) smooth(q / 0.7f) else 1f
        val travelled = ((n + move) * stride).toFloat() - wid
        if (travelled > w + wid) continue
        val cx = if (dir > 0) travelled else w - travelled
        val footY = ground + (rnd(k, 4) - 0.5f) * h * 0.035f
        val air = if (q < 0.7f) sin(PI.toFloat() * q / 0.7f) else 0f
        val jump = if (onBeat) (0.06f + 0.26f * p.drums) * p.amount else 0.08f + 0.22f * p.drums
        val lift = air * hgt * jump
        // Shadow on the grass, smaller while in the air.
        val sh = 1f - 0.4f * air * (jump / 0.3f).coerceAtMost(1f)
        drawOval(Color.Black.copy(alpha = 0.16f), Offset(cx - wid * 0.38f * sh, footY - hgt * 0.03f), Size(wid * 0.76f * sh, hgt * 0.06f))
        val pivot = Offset(cx, footY)
        // A little squash on landing (bigger on a hard beat).
        val squashBy = if (onBeat) 0.04f + 0.06f * p.drums * p.amount else 0.06f
        val squash = if (q >= 0.7f) 1f - squashBy * sin(PI.toFloat() * (q - 0.7f) / 0.3f) else 1f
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
