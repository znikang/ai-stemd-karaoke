package com.znikang.karaoke

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * The screen people look at: the animated background (Background.kt, theme
 * per song) and the KTV subtitles. Also what goes to the TV later (#8).
 */
@Composable
fun Stage(s: KaraokeState, modifier: Modifier = Modifier) {
    val level by animateFloatAsState(if (s.playing) s.level else 0f, label = "level")
    BoxWithConstraints(modifier.background(Bg)) {
        val music = s.music?.takeIf { s.bgMusic > 0f }?.let { MusicInput(it, s.position, s.playing, s.tempo, s.bgMusic) }
        Background(s.bg, level, Modifier.matchParentSize(), skip = s.bgSkip, music = music)
        val w = maxWidth.value
        val h = maxHeight.value
        val l = s.lyrics
        if (l == null || !l.hasSync) {
            // No timed lyrics (yet): the title, and what the lyrics work is doing.
            val style = ktvStyle((h * 0.085f * LocalSubtitle.current.scale).coerceIn(18f, 96f))
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = (w * 0.06f).dp, vertical = (h * 0.08f).dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedText(if (s.status == KaraokeState.Status.Empty) "點一首歌開始" else s.title, style, TextAlign.Start)
                val note = s.lyricsStatus.ifEmpty { if (l != null && !l.hasSync) "歌詞沒有時間軸" else "" }
                if (note.isNotEmpty()) Text(note, color = TextDim, fontSize = (style.fontSize.value * 0.4f).sp, modifier = Modifier.fillMaxWidth())
            }
        } else {
            KtvSubtitles(l, s.position, s.vocal, w, h)
            // Lyrics work on this song while its lyrics show (e.g. 重新對時間): how far it is.
            if (s.lyricsStatus.isNotEmpty() && !SeparationService.lyricsFinished(s.lyricsStatus)) {
                Text(
                    s.lyricsStatus, color = TextMain, fontSize = (h * 0.035f).coerceIn(11f, 22f).sp, maxLines = 1,
                    modifier = Modifier.align(Alignment.TopEnd)
                        .padding(end = (w * 0.02f).dp, top = (if (s.scoring && s.pitch != null && s.hasVocalStem)
                            h * 0.04f + (h * 0.24f).coerceIn(56f, 220f) + 6f else h * 0.02f).dp)  // under the pitch lane
                        .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
        // 音準評分: the notes and the singer along the top, the score at the end.
        if (s.scoring && s.pitch != null && s.score != null && s.hasVocalStem) {
            val laneH = (h * 0.24f).coerceIn(56f, 220f)
            PitchLane(
                s, laneH,
                Modifier.align(Alignment.TopCenter).padding(horizontal = (w * 0.03f).dp, vertical = (h * 0.04f).dp)
                    .fillMaxWidth().height(laneH.dp),
            )
            // Each phrase's score pops top-left, just under the lane, as it is sung.
            PhrasePop(
                s.score?.phrase, (h * 0.09f).coerceIn(20f, 72f),
                Modifier.align(Alignment.TopStart).padding(start = (w * 0.03f).dp, top = (h * 0.04f + laneH + 6f).dp),
            )
        }
        ScoreResultCard(s.scoreResult, (h * 0.16f).coerceIn(28f, 140f), Modifier.align(Alignment.Center))
    }
}

/** The two KTV rows, the countdown dots and the 前奏／間奏 label. */
@Composable
private fun BoxWithConstraintsScope.KtvSubtitles(l: SongLyrics, positionSec: Float, vocal: BooleanArray?, w: Float, h: Float) {
    run {
        val sub = LocalSubtitle.current
        val f = KtvLayout.frame(l, (positionSec * 1000).toLong(), vocal)
        // Big as the stage allows (times the 設定 size), but the longer of the two lines must fit the width.
        val em = maxOf(emWidth(f.top), emWidth(f.bottom), 8f)
        val size = minOf(h * 0.1f * sub.scale, w * 0.88f / em).coerceIn(14f, 120f)
        val style = ktvStyle(size).copy(color = sub.theme.rest)
        if (f.label != null) {
            Text(
                f.label, color = TextMain.copy(alpha = 0.85f), fontSize = (size * 0.55f).sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.Center),
            )
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = (w * 0.05f).dp, vertical = (h * 0.07f).dp),
            verticalArrangement = Arrangement.spacedBy((size * 0.35f).dp),
        ) {
            KtvRow(f.top, style, sub.theme, TextAlign.Start, if (f.dots > 0 && f.dotsRow == 0) f.dots else 0)
            KtvRow(f.bottom, style, sub.theme, TextAlign.End, if (f.dots > 0 && f.dotsRow == 1) f.dots else 0)
        }
    }
}

/** Approximate width of a line in ems (CJK ≈ 1, Latin ≈ 0.55), for sizing. */
private fun emWidth(line: KtvLine?): Float =
    line?.pieces?.sumOf { (c, _) -> if ((c.firstOrNull()?.code ?: 0) >= 0x2E80) 1.0 else 0.55 }?.toFloat() ?: 0f

private fun ktvStyle(size: Float) = TextStyle(
    color = TextMain, fontSize = size.sp, fontWeight = FontWeight.Bold,
    shadow = Shadow(Color.Black.copy(alpha = 0.6f), Offset(0f, 3f), blurRadius = 8f),
)

/** One subtitle row: countdown dots, then the line, the sung part filled with the KTV colour. */
@Composable
private fun KtvRow(line: KtvLine?, style: TextStyle, theme: SubtitleTheme, align: TextAlign, dots: Int) {
    if (line == null) {
        Text("", style = style)
        return
    }
    val text = buildAnnotatedString {
        if (dots > 0) withStyle(SpanStyle(color = theme.sung)) { append("●".repeat(dots) + " ") }
        for ((c, done) in line.pieces) withStyle(SpanStyle(color = lerp(theme.rest, theme.sung, done))) { append(c) }
    }
    OutlinedText(text, style, align)
}

@Composable
private fun OutlinedText(text: String, style: TextStyle, align: TextAlign) = OutlinedText(AnnotatedString(text), style, align)

/** Text with a dark outline under it, readable on any background (and on a TV). */
@Composable
private fun OutlinedText(text: AnnotatedString, style: TextStyle, align: TextAlign) {
    val stroke = style.fontSize.value * 0.14f
    Box(Modifier.fillMaxWidth()) {
        Text(
            AnnotatedString(text.text), maxLines = 1, softWrap = false, textAlign = align, modifier = Modifier.fillMaxWidth(),
            style = style.copy(color = Color.Black, shadow = null, drawStyle = Stroke(width = stroke * 2.5f, join = StrokeJoin.Round)),
        )
        Text(text, style = style, maxLines = 1, softWrap = false, textAlign = align, modifier = Modifier.fillMaxWidth())
    }
}
