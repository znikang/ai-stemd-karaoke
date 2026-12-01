package com.znikang.karaoke

import kotlin.math.ceil

/** One subtitle line on screen: lyric line [index], each character with how far it is sung (0..1). */
data class KtvLine(val index: Int, val pieces: List<Pair<String, Float>>)

/**
 * What the two KTV subtitle rows show at one moment.
 * Lines alternate between the rows: even lines on the top row (from the
 * left), odd lines on the bottom row (from the right). While a line is sung
 * the other row already shows the next one; when it is done its row moves on
 * to the line after next.
 */
data class KtvFrame(
    val top: KtvLine? = null,
    val bottom: KtvLine? = null,
    /** Countdown dots (0..4) in front of the line about to start, or 0. */
    val dots: Int = 0,
    /** Which row the dots belong to (0 top, 1 bottom). */
    val dotsRow: Int = 0,
    /** "前奏" / "間奏" with the seconds left, or null. */
    val label: String? = null,
)

object KtvLayout {
    /** A pause longer than this before the next line gets countdown dots. */
    const val DOTS_GAP_MS = 4000L
    /** A pause longer than this is an instrumental break: "前奏" / "間奏". */
    const val BREAK_MS = 8000L

    /**
     * When line [i] is done being sung (track ms): its last word when there is
     * word timing; else the end of the singing heard in the vocals ([vocal], one
     * flag per [VocalActivity.HOP_MS]) between this line and the next; else the
     * same estimate as the colour sweep.
     */
    fun lineEnd(l: SongLyrics, i: Int, vocal: BooleanArray? = null): Long {
        val ws = l.wordsOf(i)
        if (ws.isNotEmpty() && !(vocal != null && vocal.isNotEmpty() && estimated(ws))) return ws.last().timeMs + ws.last().durMs
        val start = l.timeOf(i)
        val chars = l.synced[i].text.codePointCount(0, l.synced[i].text.length)
        val next = if (i + 1 < l.synced.size) l.timeOf(i + 1) else start + chars * 400L
        val estimate = start + minOf(next - start - 150, chars * 450L + 800).coerceAtLeast(300)
        if (vocal != null && vocal.isNotEmpty()) {
            val hop = VocalActivity.HOP_MS
            val from = (start / hop).toInt().coerceIn(0, vocal.size)
            val to = (minOf(next, start + 20_000) / hop).toInt().coerceIn(from, vocal.size)
            var lastOn = -1
            for (k in from until to) if (vocal[k]) lastOn = k
            if (lastOn >= 0) return maxOf((lastOn + 1) * hop + 200, start + 300)
        }
        return estimate
    }

    /**
     * Word timing that was not heard but filled in by the aligner: every word the
     * same length, one right after the other (a line Whisper did not match gets
     * its characters spread at a fixed pace, which can run far ahead of the
     * singing). Such a line is better swept by the vocals.
     */
    fun estimated(ws: List<LyricWord>): Boolean {
        if (ws.size < 4) return false
        val d0 = ws[0].durMs
        for (k in 0 until ws.size - 1) {
            if (kotlin.math.abs(ws[k].durMs - d0) > 2) return false
            if (kotlin.math.abs(ws[k + 1].timeMs - ws[k].timeMs - ws[k].durMs) > 2) return false
        }
        return true
    }

    /**
     * Line [i] without (heard) word timing, swept as it is sung: the colour moves on only
     * while the vocals are heard (a breath or a held note waits) and is through
     * when the singing of the line ends — instead of an even sweep at a guessed
     * speed. Null when hardly any singing is heard there (then the plain sweep).
     */
    fun pacedPieces(l: SongLyrics, i: Int, nowMs: Long, vocal: BooleanArray): List<Pair<String, Float>>? {
        val text = l.synced[i].text
        val cs = text.codePoints().toArray().map { String(Character.toChars(it)) }
        if (cs.isEmpty()) return emptyList()
        val hop = VocalActivity.HOP_MS
        val start = l.timeOf(i)
        val end = lineEnd(l, i, vocal)
        val a = (start / hop).toInt().coerceIn(0, vocal.size)
        val b = (end / hop).toInt().coerceIn(a, vocal.size)
        var total = 0
        for (k in a until b) if (vocal[k]) total++
        if (total < 3) return null
        val p = when {
            nowMs <= start -> 0.0
            nowMs >= end -> 1.0
            else -> {
                val nowK = (nowMs / hop).toInt()
                var done = 0.0
                for (k in a until minOf(b, nowK)) if (vocal[k]) done++
                if (nowK in a until b && vocal[nowK]) done += (nowMs - nowK * hop).toDouble() / hop
                (done / total).coerceIn(0.0, 1.0)
            }
        }
        val at = p * cs.size
        return cs.mapIndexed { j, c -> c to (at - j).toFloat().coerceIn(0f, 1f) }
    }

    fun frame(l: SongLyrics, nowMs: Long, vocal: BooleanArray? = null): KtvFrame {
        val n = l.synced.size
        if (n == 0) return KtvFrame()
        val cur = l.lineAt(nowMs)
        if (cur == n - 1 && nowMs > lineEnd(l, cur, vocal) + 3000) return KtvFrame()  // the song is sung: clear
        fun sung(i: Int): List<Pair<String, Float>> =
            (if (vocal != null && vocal.isNotEmpty() && l.wordsOf(i).let { it.isEmpty() || estimated(it) })
                pacedPieces(l, i, nowMs, vocal) else null)
                ?: l.sungPieces(i, nowMs)
        fun line(i: Int, sung: Boolean) =
            if (i in 0 until n) KtvLine(i, if (sung) sung(i) else l.sungPieces(i, Long.MIN_VALUE / 4)) else null
        fun rows(a: KtvLine?, b: KtvLine?): Pair<KtvLine?, KtvLine?> {
            var top: KtvLine? = null
            var bottom: KtvLine? = null
            for (x in listOfNotNull(a, b)) if (x.index % 2 == 0) top = x else bottom = x
            return top to bottom
        }

        // Waiting for line `up`: before the first line, or a long enough pause after `cur`.
        val up = when {
            cur < 0 -> 0
            cur + 1 < n && nowMs > lineEnd(l, cur, vocal) + 300 && l.timeOf(cur + 1) - lineEnd(l, cur, vocal) > DOTS_GAP_MS -> cur + 1
            else -> -1
        }
        if (up >= 0) {
            val left = l.timeOf(up) - nowMs
            val pause = if (up == 0) l.timeOf(0) else l.timeOf(up) - lineEnd(l, up - 1, vocal)
            val (top, bottom) = rows(line(up, false), line(up + 1, false))
            val dots = if (left in 1..DOTS_GAP_MS) ceil(left / 1000.0).toInt().coerceIn(1, 4) else if (left > DOTS_GAP_MS) 4 else 0
            val label = if (pause > BREAK_MS && left > DOTS_GAP_MS) {
                (if (up == 0) "前奏" else "間奏") + " ${ceil(left / 1000.0).toInt()} 秒"
            } else null
            return KtvFrame(top, bottom, dots, up % 2, label)
        }
        val (top, bottom) = rows(line(cur, true), line(cur + 1, false))
        return KtvFrame(top, bottom)
    }
}
