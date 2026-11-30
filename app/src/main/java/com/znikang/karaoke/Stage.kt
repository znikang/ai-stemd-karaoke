package com.znikang.karaoke

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
 * The screen people look at: background picture + subtitles. For now the
 * background is two slow colour glows that swell with the music (real
 * generated video is #5) and the subtitle area shows the title (KTV lyrics
 * are #4). Also what goes to the TV later (#8).
 */
@Composable
fun Stage(s: KaraokeState, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "stage")
    val phase by t.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(24_000, easing = LinearEasing)), label = "phase",
    )
    val level by animateFloatAsState(if (s.playing) s.level else 0f, label = "level")

    BoxWithConstraints(
        modifier
            .background(Bg)
            .drawBehind {
                val w = size.width
                val h = size.height
                val a = phase * 2 * PI
                val r = max(w, h)
                val c1 = Offset(w * (0.3f + 0.2f * cos(a).toFloat()), h * (0.4f + 0.25f * sin(a).toFloat()))
                val c2 = Offset(w * (0.7f + 0.2f * cos(a + PI).toFloat()), h * (0.6f + 0.25f * sin(a * 2).toFloat()))
                drawRect(Brush.radialGradient(listOf(Accent.copy(alpha = 0.25f + 0.45f * level), Color.Transparent), c1, r * (0.45f + 0.2f * level)))
                drawRect(Brush.radialGradient(listOf(Glow2.copy(alpha = 0.22f + 0.35f * level), Color.Transparent), c2, r * (0.45f + 0.15f * level)))
            },
    ) {
        // Subtitle size follows the stage: readable on a phone and on a TV.
        val fontSize = (maxHeight.value * 0.085f).coerceIn(18f, 72f)
        val style = TextStyle(
            color = TextMain, fontSize = fontSize.sp,
            fontWeight = FontWeight.Bold,
            shadow = Shadow(Color.Black, Offset(0f, 2f), blurRadius = 10f),
        )
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .padding(horizontal = (maxWidth.value * 0.06f).dp, vertical = (maxHeight.value * 0.08f).dp),
            verticalArrangement = Arrangement.spacedBy((fontSize * 0.4f).dp),
        ) {
            // KTV layout: line 1 from the left, line 2 from the right.
            Text(
                if (s.status == KaraokeState.Status.Empty) "點一首歌開始" else s.title,
                style = style, maxLines = 1, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Start,
            )
            Text(
                if (s.playing) "♪ ♪ ♪" else "",
                style = style.copy(color = Accent), maxLines = 1,
                modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.End,
            )
        }
    }
}
