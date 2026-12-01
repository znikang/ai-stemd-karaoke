package com.znikang.karaoke

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.sqrt

/**
 * The phone's own microphone, listened to for 音準評分 only: the pitch of
 * what the room sings, 50 times a second. Nothing is recorded or kept, and
 * nothing is played back (what people hear does not change). Runs only while
 * a song plays with the app on screen.
 */
class PitchMic(private val onFrame: (nanos: Long, midi: Float, rms: Float) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    val isRunning get() = running

    @SuppressLint("MissingPermission")
    fun start(c: Context): Boolean {
        if (running) return true
        if (ContextCompat.checkSelfPermission(c, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return false
        // VOICE_RECOGNITION: the raw-ish mic (no gain riding / noise suppression where the phone allows).
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, HOP * 2 * 8))
        } catch (e: Exception) {
            Log.w("Karaoke", "mic", e); return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return false }
        try { rec.startRecording() } catch (e: Exception) { Log.w("Karaoke", "mic", e); rec.release(); return false }
        running = true
        thread = Thread({ loop(rec) }, "PitchMic").apply { start() }
        return true
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    private fun loop(rec: AudioRecord) {
        val w = (RATE * 0.032f).toInt()
        val span = Yin.span(w, RATE.toFloat())
        val buf = FloatArray(span)        // the newest `span` samples, oldest first
        val hop = ShortArray(HOP)
        val d = FloatArray(span)
        try {
            while (running) {
                var got = 0
                while (got < HOP && running) {
                    val r = rec.read(hop, got, HOP - got)
                    if (r <= 0) { if (r < 0) return; continue }
                    got += r
                }
                val now = System.nanoTime()
                System.arraycopy(buf, HOP, buf, 0, span - HOP)
                for (i in 0 until HOP) buf[span - HOP + i] = hop[i] / 32768f
                var acc = 0.0
                for (i in 0 until w) acc += buf[i] * buf[i]
                val rms = sqrt(acc / w).toFloat()
                val hz = if (rms > 0.001f) Yin.detect(buf, 0, w, RATE.toFloat(), d, 0.15f) else 0f
                // The analysed window ends `span - w` samples before the newest: its middle is this long ago.
                val age = ((span - w / 2).toLong() * 1_000_000_000L) / RATE
                onFrame(now - age, if (hz > 0f) Yin.midi(hz) else 0f, rms)
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    companion object {
        const val RATE = 16000
        const val HOP = RATE / 50
    }
}
