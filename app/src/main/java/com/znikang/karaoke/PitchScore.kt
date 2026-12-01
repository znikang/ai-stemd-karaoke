package com.znikang.karaoke

import kotlin.math.abs
import kotlin.math.roundToInt

/** One point of the singer's pitch on the lane: song time (s), MIDI (moved to the octave of the tune), 0..1 on pitch. */
data class TrailPoint(val t: Float, val midi: Float, val hit: Float)

/** What the stage shows while scoring: the score so far, the singer's recent pitch, and whether it counts now. */
data class ScoreView(val score: Int, val trail: List<TrailPoint>, val active: Boolean)

/** The score at the end of a song. */
data class ScoreResult(val title: String, val score: Int, val best: Boolean, val at: Long)

/**
 * 音準評分: the room's singing (from the mic, one pitch per ~20 ms) against
 * the original singer's pitch ([ref], cents per 20 ms, see RefPitch).
 *
 * The singer hears the song a little late (speaker, Bluetooth, TV) and sings
 * a little late or early, so each sung pitch is compared with the best match
 * in about −0.4 … 0 s of song time. Octaves don't count against (a man singing
 * a woman's song an octave down is on pitch), and 升降 Key moves the tune.
 * Room noise (the backing from the speaker) is learnt where nobody should be
 * singing and has to be beaten by 6 dB to count.
 */
class PitchScorer(private val ref: ShortArray) {
    private var expected = 0f
    private var got = 0f
    private var noise = 0.002f
    private val trail = ArrayDeque<TrailPoint>()
    /** How much of the song's singing has gone by (counted frames / all voiced frames). */
    private val voicedTotal = ref.count { it > 0 }.coerceAtLeast(1)

    private fun refAt(i: Int, key: Int): Float =
        if (i in ref.indices && ref[i] > 0) ref[i] / 100f + key else 0f

    /** One mic frame at song time [pos] (s): [midi] 0 when no pitch, [rms] its level. */
    @Synchronized
    fun feed(pos: Float, midi: Float, rms: Float, key: Int) {
        val center = pos - LAG
        val idx = (center * 1000 / RefPitch.HOP_MS).toInt()
        if (idx < 0 || idx >= ref.size) return
        val lo = idx - BEFORE
        val hi = idx + AFTER
        val expectSinging = refAt(idx, key) > 0f
        // Nobody should sing for ±0.3 s: what the mic hears is the room.
        if ((idx - 15..idx + 15).none { refAt(it, key) > 0f }) noise = (noise * 0.97f + rms * 0.03f).coerceIn(0.0005f, 0.2f)
        val sung = midi > 0f && rms > noise * 2f && rms > 0.002f
        if (expectSinging) expected += 1f
        if (!sung) return
        var best = 99f
        var bestRef = 0f
        for (i in lo..hi) {
            val r = refAt(i, key)
            if (r <= 0f) continue
            val d = abs(fold(midi - r))
            if (d < best) { best = d; bestRef = r }
        }
        val hit = when {
            best <= 0.75f -> 1f
            best <= 2f -> 1f - (best - 0.75f) / 1.25f
            else -> 0f
        }
        if (expectSinging) got += hit
        // On the lane: next to the note it was compared with (or the tune nearby), same octave.
        val near = if (bestRef > 0f) bestRef else (lo..hi).map { refAt(it, key) }.firstOrNull { it > 0f } ?: 0f
        val shown = if (near > 0f) midi + 12f * ((near - midi) / 12f).roundToInt() else midi
        trail.addLast(TrailPoint(center, shown, hit))
        while (trail.isNotEmpty() && (trail.first().t < center - TRAIL_S || trail.first().t > center + 0.5f)) trail.removeFirst()
    }

    /** 0..100: on-pitch singing where the original sings; a perfect take scores 100 with a little to spare. */
    @Synchronized
    fun score(): Int = if (expected < 25f) 0 else (100f * got / (FULL * expected)).roundToInt().coerceIn(0, 100)

    /** Enough of the song was sung along to give a final score. */
    @Synchronized
    fun complete(): Boolean = expected >= voicedTotal * 0.5f

    @Synchronized
    fun view(active: Boolean) = ScoreView(score(), trail.toList(), active)

    companion object {
        /** The mic hears the singer about this much after the song position they sing to. */
        const val LAG = 0.15f
        /** Search window around LAG, in 20 ms frames: 0.24 s earlier, 0.12 s later. */
        const val BEFORE = 12
        const val AFTER = 6
        const val TRAIL_S = 2f
        /** Fraction of the original's voiced frames a perfect singer gets (consonants, breaths). */
        const val FULL = 0.8f

        /** Semitone difference to the nearest octave, −6..6. */
        fun fold(d: Float): Float {
            var x = d % 12f
            if (x > 6f) x -= 12f
            if (x < -6f) x += 12f
            return x
        }
    }
}
