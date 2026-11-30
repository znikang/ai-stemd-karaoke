package com.znikang.karaoke

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.floor

/**
 * music.map (app/src/main/cpp/MusicMap.h): the beat grid, drums / bass /
 * other / vocals levels and drum hits every 20 ms, and where the song changes
 * section. Made once per song; the background reads it at the play position.
 */
class MusicMap(
    val fromStems: Boolean,
    /** Made with the separated vocals (so after separation): no need to make it again. */
    val withVocals: Boolean,
    val bpm: Float,
    val downbeat: Int,
    val beats: FloatArray,
    val switches: FloatArray,
    private val hopS: Float,
    private val channels: Int,
    private val levels: ByteArray,
) {
    val frames get() = levels.size / channels
    val hasBeats get() = beats.size >= 8

    /** Level of [ch] (DRUMS..HITS) at [sec], 0..1, interpolated. */
    fun level(ch: Int, sec: Float): Float {
        if (frames == 0 || sec < 0f) return 0f
        val x = sec / hopS
        val k = floor(x).toInt()
        if (k >= frames - 1) return if (k == frames - 1) at(k, ch) else 0f
        val f = x - k
        return at(k, ch) * (1 - f) + at(k + 1, ch) * f
    }

    private fun at(k: Int, ch: Int) = (levels[k * channels + ch].toInt() and 0xFF) / 255f

    /** Fractional beat index at [sec] (beat i at beats[i]); extrapolated before the first and after the last. */
    fun phaseAt(sec: Float): Double {
        val b = beats
        if (b.size < 2) return 0.0
        if (sec <= b[0]) return (sec - b[0]).toDouble() / (b[1] - b[0])
        val n = b.size
        if (sec >= b[n - 1]) return n - 1 + (sec - b[n - 1]).toDouble() / (b[n - 1] - b[n - 2])
        var lo = 0
        var hi = n - 1
        while (hi - lo > 1) {
            val m = (lo + hi) ushr 1
            if (b[m] <= sec) lo = m else hi = m
        }
        return lo + (sec - b[lo]).toDouble() / (b[lo + 1] - b[lo])
    }

    /** Seconds per beat around [sec]. */
    fun periodAt(sec: Float): Float {
        val b = beats
        if (b.size < 2) return 0.5f
        val i = phaseAt(sec).toInt().coerceIn(0, b.size - 2)
        val a = (i - 2).coerceAtLeast(0)
        val e = (i + 2).coerceAtMost(b.size - 1)
        return (b[e] - b[a]) / (e - a)
    }

    /** How many section changes are at or before [sec]. */
    fun section(sec: Float): Int {
        var n = 0
        while (n < switches.size && switches[n] <= sec) n++
        return n
    }

    /** Seconds since the last section change (song time), or a large number. */
    fun sinceSwitch(sec: Float): Float {
        val n = section(sec)
        return if (n == 0) 1e6f else sec - switches[n - 1]
    }

    /** Everything the background needs at [sec], with [amount] (0..1) of it. */
    fun pulse(sec: Float, amount: Float): Pulse {
        val drums = level(DRUMS, sec)
        val hit = level(HITS, sec)
        var phase = 0.0
        var beatFrac = 0f
        var beatPulse = 0f
        var isDown = false
        var inBar = 0
        var bar = 0
        if (hasBeats) {
            phase = phaseAt(sec)
            val i = floor(phase)
            beatFrac = (phase - i).toFloat()
            val beatAt = beats[i.toInt().coerceIn(0, beats.size - 1)]
            beatPulse = exp(-beatFrac * 5f) * (0.35f + 0.65f * level(DRUMS, beatAt + 0.03f))
            inBar = Math.floorMod(i.toInt() - downbeat, 4)
            isDown = inBar == 0
            bar = Math.floorDiv(i.toInt() - this.downbeat, 4)
        }
        return Pulse(
            amount = amount, drums = drums, bass = level(BASS, sec), other = level(OTHER, sec),
            vocals = level(VOCALS, sec), hit = hit, hasBeats = hasBeats, phase = phase, beatFrac = beatFrac,
            beatPulse = beatPulse, downbeat = isDown, beatInBar = inBar, bar = bar, period = periodAt(sec),
            section = section(sec), sinceSwitch = sinceSwitch(sec),
        )
    }

    companion object {
        const val DRUMS = 0
        const val BASS = 1
        const val OTHER = 2
        const val VOCALS = 3
        const val HITS = 4

        fun file(dir: File) = File(dir, "music.map")

        fun load(f: File): MusicMap? = if (f.isFile) runCatching { parse(f.readBytes()) }.getOrNull() else null

        fun parse(bytes: ByteArray): MusicMap? {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (bytes.size < 24 || bytes[0] != 'K'.code.toByte() || bytes[1] != 'M'.code.toByte() ||
                bytes[2] != 'A'.code.toByte() || bytes[3] != 'P'.code.toByte()) return null
            b.position(4)
            if (b.get().toInt() != 1) return null
            val flags = b.get().toInt()
            val channels = b.get().toInt()
            val hopMs = b.get().toInt()
            if (channels < 5 || hopMs <= 0) return null
            val bpm = b.float
            val downbeat = b.int
            val beats = FloatArray(b.int.also { require(it in 0..100_000) }) { b.float }
            val switches = FloatArray(b.int.also { require(it in 0..10_000) }) { b.float }
            val frames = b.int
            require(frames >= 0 && b.remaining() >= frames.toLong() * channels)
            val levels = ByteArray(frames * channels).also { b.get(it) }
            return MusicMap(flags and 1 != 0, flags and 2 != 0, bpm, downbeat, beats, switches, hopMs / 1000f, channels, levels)
        }
    }
}

/**
 * The music at one moment, for drawing. [amount] 0 = still (no song, paused,
 * 隨音樂 off), 1 = full. Without a map the levels come from the output peak.
 */
data class Pulse(
    val amount: Float,
    val drums: Float,
    val bass: Float,
    val other: Float,
    val vocals: Float,
    val hit: Float,
    val hasBeats: Boolean = false,
    val phase: Double = 0.0,      // fractional beat index
    val beatFrac: Float = 0f,     // 0 on the beat .. 1 just before the next
    val beatPulse: Float = 0f,    // 1 on the beat, decaying; stronger when the drums hit hard
    val downbeat: Boolean = false, // this beat starts a bar
    val beatInBar: Int = 0,       // 0..3
    val bar: Int = 0,
    val period: Float = 0.5f,     // seconds per beat
    val section: Int = 0,
    val sinceSwitch: Float = 1e6f,
) {
    companion object {
        /** No map (or 隨音樂 off): just the output peak, as before. */
        fun fromLevel(level: Float) = Pulse(0f, level, level, level, level * 0.5f, 0f)
    }
}
