package com.znikang.karaoke

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 貓咪剪影: black cat silhouettes walking along a wall at sunset, legs moving
 * step by step (two-bone legs, a walking gait), tails swaying; one cat sits
 * on the wall and flicks its tail. Original drawing. Units: L = body length,
 * origin on the ground under the body, facing right, y up = negative.
 */
fun DrawScope.drawCatSilhouettes(t: Float, level: Float) {
    val w = size.width
    val h = size.height
    val wall = h * 0.6f
    // Sunset sky, the sun going down behind the wall, roofs far away.
    drawRect(Brush.verticalGradient(listOf(Color(0xFF6B5B95), Color(0xFFE88A84), Color(0xFFFFC98B), Color(0xFFFFE2A8)), endY = wall))
    val sun = Offset(w * 0.68f, wall - h * 0.02f)
    drawCircle(Color(0xFFFFF1C9).copy(alpha = 0.35f + 0.2f * level), min(w, h) * 0.26f, sun)
    drawCircle(Color(0xFFFFE8B0), min(w, h) * 0.15f, sun)
    roofs(w, wall)
    drawRect(Color(0xFF2B2140), Offset(0f, wall), Size(w, h - wall))
    drawRect(Color(0xFF3A2E4F), Offset(0f, wall), Size(w, h * 0.012f))

    val ink = Color(0xFF15111C)
    val far = Color(0xFF2C2436)
    // One cat sitting on the wall, watching, flicking its tail.
    sittingCat(Offset(w * 0.12f, wall), min(w, h) * 0.2f, t, ink)
    // Walking cats, one every 4.5 s, either way.
    val interval = 4.5f
    for (k in floor((t - 60f) / interval).toInt()..floor(t / interval).toInt()) {
        if (k < 0) continue
        val len = min(w, h) * 0.22f * (0.85f + 0.25f * rnd(k, 31))
        val cycle = 0.9f + 0.25f * rnd(k, 32)              // s per full step cycle
        val speed = STRIDE * len / (STANCE * cycle)         // feet don't slide
        val age = t - k * interval
        val travelled = age * speed - len
        if (travelled > w + len) continue
        val dir = if (rnd(k, 33) < 0.5f) 1f else -1f
        val x = if (dir > 0) travelled else w - travelled
        walkingCat(Offset(x, wall), len, (age / cycle) % 1f, dir, t * (1.6f + rnd(k, 34)) + k, ink, far)
    }
}

private const val STRIDE = 0.42f   // body lengths per step cycle
private const val STANCE = 0.6f    // share of the cycle a paw is on the ground
private const val HIP = -0.47f     // hip / shoulder height

private class Leg(val x: Float, val front: Boolean, val offset: Float, val far: Boolean)

/** Lateral walk: hind-far, front-far, hind-near, front-near. */
private val LEGS = listOf(
    Leg(-0.36f, false, 0.0f, true), Leg(0.34f, true, 0.25f, true),
    Leg(-0.30f, false, 0.5f, false), Leg(0.40f, true, 0.75f, false),
)

private fun DrawScope.walkingCat(foot: Offset, l: Float, phase: Float, dir: Float, tail: Float, ink: Color, far: Color) {
    fun p(x: Float, y: Float) = Offset(foot.x + x * l, foot.y + y * l)
    scale(dir, 1f, pivot = foot) {
        val bob = sin(phase * 4 * PI.toFloat()) * 0.01f
        // Far legs first (a shade lighter), then the body, then the near legs.
        for (lg in LEGS.filter { it.far }) drawLeg(lg, phase, bob, l, ::p, far)
        // Tail.
        val sw = sin(tail) * 0.07f
        val tp = Path().apply {
            moveTo(p(-0.5f, -0.62f + bob).x, p(-0.5f, -0.62f + bob).y)
            cubicTo(p(-0.72f, -0.64f).x, p(-0.72f, -0.64f).y, p(-0.8f, -1.0f + sw).x, p(-0.8f, -1.0f + sw).y,
                p(-0.66f + sw, -1.14f + sw).x, p(-0.66f + sw, -1.14f + sw).y)
            quadraticTo(p(-0.58f + sw, -1.18f + sw).x, p(-0.58f + sw, -1.18f + sw).y, p(-0.57f + sw, -1.1f + sw).x, p(-0.57f + sw, -1.1f + sw).y)
        }
        drawPath(tp, ink, style = Stroke(width = 0.05f * l, cap = StrokeCap.Round))
        // Body (long, a little dip in the back), haunch, shoulder.
        val b = Path().apply {
            moveTo(p(-0.52f, -0.56f + bob).x, p(-0.52f, -0.56f + bob).y)
            cubicTo(p(-0.46f, -0.72f + bob).x, p(-0.46f, -0.72f + bob).y, p(0.05f, -0.6f + bob).x, p(0.05f, -0.6f + bob).y, p(0.34f, -0.67f + bob).x, p(0.34f, -0.67f + bob).y)
            cubicTo(p(0.46f, -0.68f + bob).x, p(0.46f, -0.68f + bob).y, p(0.52f, -0.6f + bob).x, p(0.52f, -0.6f + bob).y, p(0.48f, -0.5f + bob).x, p(0.48f, -0.5f + bob).y)
            cubicTo(p(0.4f, -0.42f + bob).x, p(0.4f, -0.42f + bob).y, p(0.2f, -0.41f + bob).x, p(0.2f, -0.41f + bob).y, p(0.05f, -0.43f + bob).x, p(0.05f, -0.43f + bob).y)
            cubicTo(p(-0.2f, -0.43f + bob).x, p(-0.2f, -0.43f + bob).y, p(-0.45f, -0.4f + bob).x, p(-0.45f, -0.4f + bob).y, p(-0.52f, -0.5f + bob).x, p(-0.52f, -0.5f + bob).y)
            close()
        }
        drawPath(b, ink)
        drawCircle(ink, 0.14f * l, p(-0.37f, -0.55f + bob))
        drawCircle(ink, 0.11f * l, p(0.34f, -0.57f + bob))

        // Head: round, flat face (no snout), close to the shoulders, big upright ears.
        val hb = bob + sin(phase * 4 * PI.toFloat() + 1f) * 0.008f
        val neck = Path().apply {
            moveTo(p(0.28f, -0.65f + bob).x, p(0.28f, -0.65f + bob).y)
            lineTo(p(0.46f, -0.8f + hb).x, p(0.46f, -0.8f + hb).y)
            lineTo(p(0.56f, -0.62f + hb).x, p(0.56f, -0.62f + hb).y)
            lineTo(p(0.42f, -0.48f + bob).x, p(0.42f, -0.48f + bob).y)
            close()
        }
        drawPath(neck, ink)
        drawCircle(ink, 0.125f * l, p(0.53f, -0.72f + hb))
        drawCircle(ink, 0.035f * l, p(0.64f, -0.69f + hb))   // a little nose, not a snout
        triangle(p(0.43f, -0.79f + hb), p(0.45f, -0.97f + hb), p(0.53f, -0.83f + hb), ink)
        triangle(p(0.54f, -0.83f + hb), p(0.61f, -0.97f + hb), p(0.645f, -0.76f + hb), ink)
        for (lg in LEGS.filter { !it.far }) drawLeg(lg, phase, bob, l, ::p, ink)
    }
}

/** One leg: the paw follows the gait (on the ground, then a lifted swing); the joint by two-bone IK. */
private fun DrawScope.drawLeg(leg: Leg, phase: Float, bob: Float, l: Float, p: (Float, Float) -> Offset, c: Color) {
    val q = (phase + leg.offset) % 1f
    val fx: Float
    val fy: Float
    if (q < STANCE) {
        fx = leg.x + STRIDE * (0.5f - q / STANCE)
        fy = 0f
    } else {
        val s = (q - STANCE) / (1f - STANCE)
        val e = s * s * (3 - 2 * s)
        fx = leg.x + STRIDE * (-0.5f + e)
        fy = -0.08f * sin(PI.toFloat() * s)
    }
    val hip = p(leg.x, HIP + bob)
    val paw = p(fx, fy - 0.02f)
    val a = 0.255f * l
    val b = 0.255f * l
    val d = hypot(paw.x - hip.x, paw.y - hip.y).coerceIn(1f, a + b - 0.5f)
    val th = atan2(paw.y - hip.y, paw.x - hip.x)
    val al = acos(((a * a + d * d - b * b) / (2 * a * d)).coerceIn(-1f, 1f))
    // Hind legs: the joint (hock) points back; front legs: the wrist points forward.
    val ang = if (leg.front) th - al else th + al
    val knee = Offset(hip.x + a * cos(ang), hip.y + a * sin(ang))
    drawLine(c, hip, knee, strokeWidth = (if (leg.front) 0.075f else 0.1f) * l, cap = StrokeCap.Round)
    drawLine(c, knee, paw, strokeWidth = 0.055f * l, cap = StrokeCap.Round)
    drawCircle(c, 0.038f * l, Offset(paw.x + 0.015f * l, paw.y))
}

private fun DrawScope.sittingCat(foot: Offset, l: Float, t: Float, ink: Color) {
    fun p(x: Float, y: Float) = Offset(foot.x + x * l, foot.y + y * l)
    // Tail on the wall, the tip flicking now and then.
    val flick = sin(t * 2.2f) * 0.05f + (if ((t % 6f) < 0.6f) sin((t % 6f) * 10f) * 0.08f else 0f)
    val tail = Path().apply {
        moveTo(p(-0.26f, -0.03f).x, p(-0.26f, -0.03f).y)
        cubicTo(p(-0.5f, 0f).x, p(-0.5f, 0f).y, p(-0.62f, -0.04f + flick).x, p(-0.62f, -0.04f + flick).y,
            p(-0.56f, -0.16f + flick).x, p(-0.56f, -0.16f + flick).y)
    }
    drawPath(tail, ink, style = Stroke(width = 0.06f * l, cap = StrokeCap.Round))
    val body = Path().apply {
        moveTo(p(-0.3f, 0f).x, p(-0.3f, 0f).y)
        cubicTo(p(-0.36f, -0.36f).x, p(-0.36f, -0.36f).y, p(-0.18f, -0.62f).x, p(-0.18f, -0.62f).y, p(0.02f, -0.7f).x, p(0.02f, -0.7f).y)
        cubicTo(p(0.13f, -0.72f).x, p(0.13f, -0.72f).y, p(0.2f, -0.6f).x, p(0.2f, -0.6f).y, p(0.18f, -0.45f).x, p(0.18f, -0.45f).y)
        cubicTo(p(0.16f, -0.3f).x, p(0.16f, -0.3f).y, p(0.24f, -0.1f).x, p(0.24f, -0.1f).y, p(0.22f, 0f).x, p(0.22f, 0f).y)
        close()
    }
    drawPath(body, ink)
    drawLine(ink, p(0.12f, -0.42f), p(0.15f, -0.01f), strokeWidth = 0.06f * l, cap = StrokeCap.Round)
    // Head, looking about slowly.
    val look = sin(t * 0.4f) * 0.03f
    drawCircle(ink, 0.14f * l, p(0.05f + look, -0.82f))
    triangle(p(-0.07f + look, -0.88f), p(-0.04f + look, -1.03f), p(0.03f + look, -0.93f), ink)
    triangle(p(0.07f + look, -0.93f), p(0.13f + look, -1.03f), p(0.17f + look, -0.87f), ink)
}

private fun DrawScope.triangle(a: Offset, b: Offset, c: Offset, color: Color) {
    drawPath(Path().apply { moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(c.x, c.y); close() }, color)
}

/** Roofs and chimneys far away, along the horizon. */
private fun DrawScope.roofs(w: Float, base: Float) {
    val c = Color(0xFF8E6A8F).copy(alpha = 0.55f)
    var x = -w * 0.02f
    var i = 0
    while (x < w) {
        val rw = w * (0.08f + 0.07f * rnd(i, 41))
        val rh = base * (0.06f + 0.06f * rnd(i, 42))
        val path = Path().apply {
            moveTo(x, base)
            lineTo(x, base - rh)
            lineTo(x + rw / 2, base - rh - rw * 0.25f)
            lineTo(x + rw, base - rh)
            lineTo(x + rw, base)
            close()
        }
        drawPath(path, c)
        if (rnd(i, 43) < 0.4f) drawRect(c, Offset(x + rw * 0.7f, base - rh - rw * 0.25f), Size(rw * 0.08f, rw * 0.2f))
        x += rw * (0.9f + 0.3f * rnd(i, 44))
        i++
    }
}
