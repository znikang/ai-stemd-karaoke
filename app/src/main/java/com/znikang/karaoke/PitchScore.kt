package com.znikang.karaoke

import kotlin.math.abs
import kotlin.math.roundToInt

/** One point of the singer's pitch on the lane: song time (s), MIDI (moved to the octave of the tune), 0..1 on pitch. */
data class TrailPoint(val t: Float, val midi: Float, val hit: Float)

/** The score of one sung phrase, shown as it ends; [seq] counts phrases scored (a new one pops). */
data class PhraseScore(val score: Int, val seq: Int)

/** What the stage shows while scoring: the score so far, the singer's recent pitch, whether it counts now, the last phrase's score. */
data class ScoreView(val score: Int, val trail: List<TrailPoint>, val active: Boolean, val phrase: PhraseScore? = null)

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

    /**
     * The original's phrases (frame ranges): singing with gaps under 0.5 s
     * joined, at least 1 s of it. Each is scored on its own as it ends.
     */
    val phrases: List<IntRange> = buildList {
        var start = -1
        var end = -1
        var voiced = 0
        fun close() { if (start >= 0 && voiced >= 50) add(start..end); start = -1; voiced = 0 }
        for (i in ref.indices) {
            if (ref[i] <= 0) continue
            if (start >= 0 && i - end > 25) close()
            if (start < 0) start = i
            end = i
            voiced++
        }
        close()
    }
    private val pExp = FloatArray(phrases.size)
    private val pGot = FloatArray(phrases.size)
    private val pSung = IntArray(phrases.size)
    private val pDone = BooleanArray(phrases.size)
    private var phrase: PhraseScore? = null
    private var seq = 0

    /** The phrase [idx] is in (or -1). */
    private fun phraseOf(idx: Int): Int {
        var lo = 0
        var hi = phrases.size - 1
        while (lo <= hi) {
            val m = (lo + hi) / 2
            val r = phrases[m]
            when {
                idx < r.first -> hi = m - 1
                idx > r.last -> lo = m + 1
                else -> return m
            }
        }
        return -1
    }

    /** Phrases that ended by [idx] and were sung along get their score (once). */
    private fun closePhrases(idx: Int) {
        for (p in phrases.indices) {
            val r = phrases[p]
            if (r.last + 5 > idx) break
            if (pDone[p]) continue
            pDone[p] = true
            if (pSung[p] < 10 || pExp[p] < 0.5f * r.count { ref[it] > 0 }) continue  // not sung / skipped past
            phrase = PhraseScore((100f * pGot[p] / (FULL * pExp[p])).roundToInt().coerceIn(0, 100), ++seq)
        }
    }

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
        val ph = phraseOf(idx)
        closePhrases(idx)
        if (expectSinging) {
            expected += 1f
            if (ph >= 0) pExp[ph] += 1f
        }
        if (!sung) return
        if (ph >= 0) pSung[ph]++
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
        if (expectSinging) {
            got += hit
            if (ph >= 0) pGot[ph] += hit
        }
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
    fun view(active: Boolean) = ScoreView(score(), trail.toList(), active, phrase)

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
