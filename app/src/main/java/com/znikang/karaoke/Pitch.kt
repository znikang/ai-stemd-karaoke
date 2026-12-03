package com.znikang.karaoke

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** YIN pitch detection (de Cheveigné & Kawahara), for a singing voice. */
object Yin {
    const val MIN_HZ = 70f
    const val MAX_HZ = 1050f

    /** Samples [detect] reads from `off`: the window plus the longest lag. */
    fun span(w: Int, rate: Float) = w + (rate / MIN_HZ).toInt() + 2

    /**
     * Pitch in Hz of x[off ..< off + span(w, rate)], or 0 when it is not
     * periodic enough (noise, consonants, several instruments at once).
     * [d] is scratch of at least span(w, rate) floats.
     */
    fun detect(x: FloatArray, off: Int, w: Int, rate: Float, d: FloatArray, threshold: Float = 0.15f): Float {
        val tauMin = (rate / MAX_HZ).toInt().coerceAtLeast(2)
        val tauMax = (rate / MIN_HZ).toInt()
        var running = 0f
        d[0] = 1f
        for (tau in 1..tauMax + 1) {
            var s = 0f
            var j = off
            val end = off + w
            while (j < end) {
                val q = x[j] - x[j + tau]
                s += q * q
                j++
            }
            running += s
            d[tau] = if (running > 0f) s * tau / running else 1f
        }
        var best = -1
        var tau = tauMin
        while (tau <= tauMax) {
            if (d[tau] < threshold) {
                while (tau + 1 <= tauMax && d[tau + 1] < d[tau]) tau++
                best = tau
                break
            }
            tau++
        }
        if (best < 0) return 0f
        val a = d[best - 1]
        val b = d[best]
        val c = d[best + 1]
        val den = a + c - 2 * b
        val shift = if (abs(den) > 1e-9f) (0.5f * (a - c) / den).coerceIn(-1f, 1f) else 0f
        return rate / (best + shift)
    }

    fun midi(hz: Float): Float = 69f + 12f * (ln(hz / 440f) / ln(2f))
}

/**
 * The original singer's pitch every 20 ms, from the separated vocals: what
 * 音準評分 compares the room's singing with. Kept next to the song as
 * vocal.pitch (16-bit cents above MIDI 0 per frame, 0 = no pitch).
 */
object RefPitch {
    const val HOP_MS = 20

    /** Cached in vocal.pitch; else worked out from [wavFile] (the vocals as a 16-bit WAV). */
    fun load(c: android.content.Context, key: String, wavFile: File?): ShortArray? {
        val cache = File(Songs.dir(c, key), "vocal.pitch")
        if (cache.isFile && cache.length() >= 2) {
            val bb = ByteBuffer.wrap(cache.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            return ShortArray(bb.remaining() / 2) { bb.short }
        }
        val wav = wavFile ?: return null
        if (wav.length() <= 44) return null
        val cents = runCatching { compute(wav) }.getOrNull() ?: return null
        runCatching {
            val bb = ByteBuffer.allocate(cents.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (v in cents) bb.putShort(v)
            cache.writeBytes(bb.array())
        }
        return cents
    }

    /** Cached in vocal.pitch; else worked out from the vocals in memory. */
    fun load(c: android.content.Context, key: String, vocals: Pcm?): ShortArray? {
        val cache = File(Songs.dir(c, key), "vocal.pitch")
        if (cache.isFile && cache.length() >= 2) return load(c, key, null as File?)
        val p = vocals ?: return null
        val factor = (p.rate / 11025f).roundToInt().coerceAtLeast(1)
        val cents = runCatching { track(p.mono(factor), p.rate.toFloat() / factor) }.getOrNull() ?: return null
        runCatching {
            val bb = ByteBuffer.allocate(cents.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (v in cents) bb.putShort(v)
            cache.writeBytes(bb.array())
        }
        return cents
    }

    /** 16-bit PCM WAV -> cents per 20 ms. */
    fun compute(wav: File): ShortArray {
        val (x, rate) = readMono(wav)
        return track(x, rate)
    }

    /** The WAV as mono floats, averaged down to about 11 kHz (plenty for a voice's pitch). */
    fun readMono(wav: File): Pair<FloatArray, Float> {
        RandomAccessFile(wav, "r").use { f ->
            val h = ByteArray(44)
            f.readFully(h)
            val hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            val channels = hb.getShort(22).toInt().coerceAtLeast(1)
            val rate = hb.getInt(24).coerceAtLeast(1)
            require(hb.getShort(34).toInt() == 16) { "only 16-bit WAV" }
            val factor = (rate / 11025f).roundToInt().coerceAtLeast(1)
            val frames = ((f.length() - 44) / (2 * channels)).toInt()
            val out = FloatArray(frames / factor)
            val chunk = ByteArray(4096 * 2 * channels * factor)
            val bb = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
            var o = 0
            val scale = 1f / (32768f * channels * factor)
            while (o < out.size) {
                val want = minOf(4096, out.size - o)
                val bytes = want * 2 * channels * factor
                f.readFully(chunk, 0, bytes)
                bb.rewind()
                for (k in 0 until want) {
                    var s = 0f
                    for (i in 0 until channels * factor) s += bb.short
                    out[o++] = s * scale
                }
            }
            return out to rate.toFloat() / factor
        }
    }

    /** Pitch track of a voice: loud enough parts only, short blips dropped, octave slips mended. */
    fun track(x: FloatArray, rate: Float): ShortArray {
        val hop = (rate * HOP_MS / 1000).toInt()
        val w = (rate * 0.032f).toInt()
        val need = Yin.span(w, rate)
        val n = if (x.size > need) (x.size - need) / hop + 1 else 0
        if (n == 0) return ShortArray(0)
        val rms = FloatArray(n) { k ->
            var acc = 0.0
            val o = k * hop
            for (j in o until o + w) acc += x[j] * x[j]
            sqrt(acc / w).toFloat()
        }
        val loud = rms.sorted()[minOf(n - 1, (n * 0.9).toInt())]
        val gate = maxOf(loud * 0.1f, 0.002f)   // −20 dB under the loud parts: leaves separation bleed out
        val d = FloatArray(need)
        val m = FloatArray(n)                    // MIDI, 0 = none
        for (k in 0 until n) {
            if (rms[k] < gate) continue
            val hz = Yin.detect(x, k * hop, w, rate, d, 0.12f)
            if (hz > 0f) m[k] = Yin.midi(hz)
        }
        clean(m)
        return ShortArray(n) { if (m[it] > 0f) (m[it] * 100).roundToInt().coerceIn(1, Short.MAX_VALUE.toInt()).toShort() else 0 }
    }

    /** Drops voiced runs under 60 ms, pulls octave slips back to their neighbours, median-of-3 smooths. */
    fun clean(m: FloatArray) {
        val n = m.size
        var k = 0
        while (k < n) {
            if (m[k] <= 0f) { k++; continue }
            var e = k
            while (e < n && m[e] > 0f) e++
            if (e - k < 3) for (i in k until e) m[i] = 0f
            k = e
        }
        val src = m.copyOf()
        for (i in 0 until n) {
            if (src[i] <= 0f) continue
            val around = (maxOf(0, i - 4)..minOf(n - 1, i + 4)).map { src[it] }.filter { it > 0f }.sorted()
            val med = around[around.size / 2]
            val diff = src[i] - med
            if (abs(diff - 12f) < 1.5f) m[i] = src[i] - 12f
            else if (abs(diff + 12f) < 1.5f) m[i] = src[i] + 12f
        }
        val o = m.copyOf()
        for (i in 1 until n - 1) {
            if (o[i - 1] > 0f && o[i] > 0f && o[i + 1] > 0f) {
                val a = o[i - 1]; val b = o[i]; val c = o[i + 1]
                m[i] = maxOf(minOf(a, b), minOf(maxOf(a, b), c))
            }
        }
    }

    /** The middle of the song's range (5th..95th percentile of its notes), in MIDI. */
    fun range(cents: ShortArray): Pair<Float, Float>? {
        val v = cents.filter { it > 0 }.map { it / 100f }.sorted()
        if (v.size < 10) return null
        return v[(v.size * 0.05).toInt()] to v[minOf(v.size - 1, (v.size * 0.95).toInt())]
    }
}
