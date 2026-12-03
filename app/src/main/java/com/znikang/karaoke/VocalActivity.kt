package com.znikang.karaoke

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Where the separated vocals have singing, every 0.1 s — the Mac app's
 * vocalActivity (chords) on the phone: louder than −24 dB below the vocals'
 * loud parts (separation leaves a quieter bleed), never below −50 dBFS, with
 * gaps under ½ s (breaths) filled in. Used to see when a line is really done
 * and where the 間奏 is.
 */
object VocalActivity {
    const val HOP_MS = 100L

    /** Cached next to the song as one byte per 0.1 s; computed from vocals.wav the first time. */
    /** Cached in vocal.act; else worked out from [wavFile] (the vocals as a WAV) or vocals.wav if there. */
    fun load(c: android.content.Context, key: String, wavFile: File? = null): BooleanArray? {
        val cache = File(Songs.dir(c, key), "vocal.act")
        if (cache.isFile && cache.length() > 0) return cache.readBytes().map { it != 0.toByte() }.toBooleanArray()
        val wav = wavFile ?: Songs.vocals(c, key)
        if (wav.length() <= 44) return null
        val on = runCatching { compute(wav) }.getOrNull() ?: return null
        runCatching { cache.writeBytes(ByteArray(on.size) { if (on[it]) 1 else 0 }) }
        return on
    }

    /** Cached in vocal.act; else worked out from the vocals in memory. */
    fun load(c: android.content.Context, key: String, vocals: Pcm?): BooleanArray? {
        val cache = File(Songs.dir(c, key), "vocal.act")
        if (cache.isFile && cache.length() > 0) return cache.readBytes().map { it != 0.toByte() }.toBooleanArray()
        val p = vocals ?: return load(c, key, null as File?)
        val on = runCatching { compute(p) }.getOrNull() ?: return null
        runCatching { cache.writeBytes(ByteArray(on.size) { if (on[it]) 1 else 0 }) }
        return on
    }

    /** The vocals in memory -> activity per 0.1 s (read a hop at a time). */
    fun compute(p: Pcm): BooleanArray {
        val rate = p.rate.coerceAtLeast(1)
        val hop = (rate * HOP_MS / 1000).toInt().coerceAtLeast(1)
        val n = (p.frames / hop).toInt()
        val rms = FloatArray(n)
        val buf = ByteBuffer.allocateDirect(hop * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (k in 0 until n) {
            val got = NativeBridge.pcmRead(p.handle, k.toLong() * hop, hop, buf)
            val sb = buf.asShortBuffer()
            var acc = 0.0
            for (i in 0 until got) {
                val m = (sb.get(2 * i) + sb.get(2 * i + 1)) / 65536f
                acc += m * m
            }
            rms[k] = sqrt(acc / hop).toFloat()
        }
        return activity(rms)
    }

    /** 16-bit PCM WAV (as WavIO writes it) -> activity per 0.1 s. */
    fun compute(wav: File): BooleanArray {
        RandomAccessFile(wav, "r").use { f ->
            val h = ByteArray(44)
            f.readFully(h)
            val hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            val channels = hb.getShort(22).toInt().coerceAtLeast(1)
            val rate = hb.getInt(24).coerceAtLeast(1)
            val bits = hb.getShort(34).toInt()
            require(bits == 16) { "only 16-bit WAV" }
            val hopFrames = (rate * HOP_MS / 1000).toInt().coerceAtLeast(1)
            val frameBytes = 2 * channels
            val total = ((f.length() - 44) / frameBytes).toInt()
            val n = total / hopFrames
            val rms = FloatArray(n)
            val buf = ByteArray(hopFrames * frameBytes)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            for (k in 0 until n) {
                f.readFully(buf)
                bb.rewind()
                var acc = 0.0
                for (i in 0 until hopFrames) {
                    var m = 0f
                    for (ch in 0 until channels) m += bb.short / 32768f
                    m /= channels
                    acc += m * m
                }
                rms[k] = sqrt(acc / hopFrames).toFloat()
            }
            return activity(rms)
        }
    }

    /** The thresholding and breath filling, on RMS levels (0..1) per hop. */
    fun activity(rms: FloatArray): BooleanArray {
        val n = rms.size
        if (n == 0) return BooleanArray(0)
        val loud = rms.sorted()[minOf(n - 1, (n * 0.9).toInt())]
        if (loud <= 1e-4f) return BooleanArray(n)
        val floor = maxOf(loud * 0.063f, 0.003f)  // −24 dB, and never below −50 dBFS
        val on = BooleanArray(n) { rms[it] > floor }
        val fill = (500 / HOP_MS).toInt()
        var last = -1_000_000
        for (k in 0 until n) {
            if (!on[k]) continue
            if (k - last in 2..fill) for (g in last + 1 until k) on[g] = true
            last = k
        }
        return on
    }
}
