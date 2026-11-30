package com.znikang.karaoke

/** Called from native code during separation, on the separating thread. */
fun interface ProgressListener {
    fun onProgress(progress: Float)
}

/** Thin JNI layer over StemDJ's engine (one deck). See app/src/main/cpp/karaoke_jni.cpp. */
object NativeBridge {
    init {
        System.loadLibrary("karaoke")
    }

    external fun create(): Long
    external fun destroy(handle: Long)

    /** Opens the Oboe output stream. */
    external fun start(handle: Long): Boolean
    external fun stop(handle: Long)

    /**
     * Blocking file read: WAV paths, stem 0 = accompaniment (or the original),
     * stem 1 = vocals. @return null on success, otherwise an error message.
     */
    external fun loadStems(handle: Long, paths: Array<String>): String?
    /** Frees tracks the audio thread has released. Call periodically. */
    external fun collectGarbage(handle: Long)

    external fun setPlaying(handle: Long, playing: Boolean)
    external fun seek(handle: Long, seconds: Double)
    external fun setStemGain(handle: Long, stem: Int, gain: Float)
    external fun setStemMute(handle: Long, stem: Int, muted: Boolean)
    external fun setMasterGain(handle: Long, gain: Float)

    /** out = [positionSec, durationSec, playing, peak, loaded] */
    external fun getState(handle: Long, out: FloatArray)

    // --- separation (blocking: background thread) ---
    /** htdemucs parts manifest (ONNX, CPU). @return null on success, else an error. */
    external fun loadModel(handle: Long, manifestPath: String): String?
    /** inWav -> outDir/instrumental.wav + outDir/vocals.wav. @return null, "cancelled" or an error. */
    external fun separate(handle: Long, inWav: String, outDir: String, listener: ProgressListener?): String?
    external fun cancelSeparation(handle: Long)
}
