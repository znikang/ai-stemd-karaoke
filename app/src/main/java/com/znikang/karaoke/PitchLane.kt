package com.znikang.karaoke

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min

/** Seconds of song shown before / after the 「現在」 line. */
private const val PAST_S = 1.2f
private const val AHEAD_S = 3.8f

/**
 * 音準評分 on the stage: the original singer's notes scrolling right to left
 * as bars, the room's singing as dots (coloured by how close it is), and the
 * score so far. [heightDp] is the lane's height.
 */
@Composable
fun PitchLane(s: KaraokeState, heightDp: Float, modifier: Modifier = Modifier) {
    val ref = s.pitch ?: return
    val view = s.score ?: return
    val theme = LocalSubtitle.current.theme
    // The song's range (plus the key), with room for the singer around it.
    val range = remember(ref) { RefPitch.range(ref) } ?: return
    val lo = min(range.first, range.second - 10f) - 2f + s.key
    val hi = range.second + 2f + s.key
    // Smooth scrolling between the ~30 Hz position polls.
    val now = rememberSmoothPosition(s.position, s.playing, s.tempo)
    Box(modifier) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            drawRoundRect(Color.Black.copy(alpha = 0.28f), cornerRadius = CornerRadius(h * 0.08f))
            val nowX = w * 0.24f
            fun x(t: Float) = nowX + (t - now) / (PAST_S + AHEAD_S) * w
            fun y(m: Float) = h * (0.92f - 0.84f * ((m - lo) / (hi - lo)).coerceIn(0f, 1f))
            val bar = h / (hi - lo) * 0.9f
            // The tune: runs of frames on (about) one note become one bar.
            val hop = RefPitch.HOP_MS / 1000f
            val first = max(0, ((now - PAST_S) / hop).toInt())
            val last = min(ref.size - 1, ((now + AHEAD_S) / hop).toInt() + 1)
            var i = first
            while (i <= last) {
                if (ref[i] <= 0) { i++; continue }
                val start = i
                var sum = 0f
                while (i <= last && ref[i] > 0 && kotlin.math.abs(ref[i] - ref[start]) < 70) { sum += ref[i] / 100f; i++ }
                val m = sum / (i - start) + s.key
                val x0 = x(start * hop)
                val x1 = x(i * hop)
                val sung = x1 < nowX
                drawRoundRect(
                    (if (sung) theme.sung else Color.White).copy(alpha = if (sung) 0.45f else 0.55f),
                    Offset(x0, y(m) - bar / 2), Size(max(2f, x1 - x0 - 1f), bar), CornerRadius(bar / 2),
                )
            }
            drawLine(Color.White.copy(alpha = 0.7f), Offset(nowX, h * 0.04f), Offset(nowX, h * 0.96f), strokeWidth = 2f)
            // The singer: dots where they were compared, red (off) .. the 字幕 colour (on pitch).
            val off = Color(0xFFFF6B6B)
            for (p in view.trail) {
                val px = x(p.t)
                if (px < 0f || px > nowX + 4f) continue
                val fade = 1f - ((now - p.t) / PAST_S).coerceIn(0f, 1f) * 0.6f
                drawCircle(lerp(off, theme.sung, p.hit).copy(alpha = fade), bar * 0.55f, Offset(px, y(p.midi)))
            }
        }
        Column(Modifier.align(Alignment.TopEnd).padding(horizontal = 10.dp, vertical = 4.dp), horizontalAlignment = Alignment.End) {
            Text("${view.score}", color = TextMain, fontSize = (heightDp * 0.32f).coerceIn(14f, 48f).sp, fontWeight = FontWeight.Bold)
            if (!view.active) Text("伴唱時評分", color = TextDim, fontSize = (heightDp * 0.12f).coerceIn(9f, 16f).sp)
        }
    }
}

/** The play position moving on every frame between polls. */
@Composable
private fun rememberSmoothPosition(position: Float, playing: Boolean, tempo: Float): Float {
    val anchor = remember { floatArrayOf(0f, 0f) }  // polled position, at (seconds on the frame clock)
    val clock by produceState(0f) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { value = (it - start) / 1e9f }
    }
    if (anchor[0] != position) { anchor[0] = position; anchor[1] = clock }
    return if (playing) position + (clock - anchor[1]).coerceIn(0f, 0.25f) * tempo else position
}

/** The end of a song: the score, big, for a few seconds. */
@Composable
fun ScoreResultCard(result: ScoreResult?, sizeDp: Float, modifier: Modifier = Modifier) {
    val last = remember { mutableStateOf<ScoreResult?>(null) }  // still shown while it fades out
    if (result != null) last.value = result
    AnimatedVisibility(result != null, modifier, enter = fadeIn() + scaleIn(initialScale = 0.7f), exit = fadeOut()) {
        val r = last.value ?: return@AnimatedVisibility
        val theme = LocalSubtitle.current.theme
        Column(
            Modifier.background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(20.dp)).padding(horizontal = 32.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(r.title, color = TextDim, fontSize = (sizeDp * 0.18f).sp, maxLines = 1)
            Text("${r.score} 分", color = theme.sung, fontSize = sizeDp.sp, fontWeight = FontWeight.Bold)
            val word = when {
                r.score >= 95 -> "完美！"
                r.score >= 85 -> "太厲害了"
                r.score >= 70 -> "唱得很好"
                r.score >= 50 -> "不錯喔"
                else -> "再接再厲"
            }
            Text(if (r.best) "$word　新紀錄！" else word, color = TextMain, fontSize = (sizeDp * 0.24f).sp, fontWeight = FontWeight.Bold)
        }
    }
}

/**
 * The phrase just sung, popped in the corner as it ends: its score and a word,
 * springing in and fading after a moment.
 */
@Composable
fun PhrasePop(phrase: PhraseScore?, sizeDp: Float, modifier: Modifier = Modifier) {
    val p = phrase ?: return
    val anim = remember { Animatable(0f) }
    LaunchedEffect(p.seq) {
        anim.snapTo(0f)
        anim.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 500f))
        delay(1_300)
        anim.animateTo(0f, tween(400))
    }
    val v = anim.value
    if (v <= 0.01f) return
    val (word, color) = when {
        p.score >= 90 -> "完美" to Color(0xFFFFD54F)
        p.score >= 75 -> "很棒" to Color(0xFF81C784)
        p.score >= 55 -> "不錯" to Color(0xFF64B5F6)
        else -> "加油" to Color(0xFFFF8A80)
    }
    Column(
        modifier.graphicsLayer {
            scaleX = 0.6f + 0.4f * v; scaleY = 0.6f + 0.4f * v
            alpha = v.coerceIn(0f, 1f)
            transformOrigin = TransformOrigin(0f, 0f)
        }.background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(14.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Text(word, color = color, fontSize = (sizeDp * 0.38f).sp, fontWeight = FontWeight.Bold)
        Text("${p.score}", color = TextMain, fontSize = sizeDp.sp, fontWeight = FontWeight.Bold)
    }
}
