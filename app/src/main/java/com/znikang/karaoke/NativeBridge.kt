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
    /** 升降 Key in semitones (-12..12), tempo unchanged. */
    external fun setTranspose(handle: Long, semitones: Float)
    /** 速度 (1 = normal), key unchanged. */
    external fun setTempo(handle: Long, rate: Float)

    /** out = [positionSec (as heard: output latency taken off), durationSec, playing, peak, loaded, latencySec] */
    external fun getState(handle: Long, out: FloatArray)

    // --- separation (blocking: background thread; runs in the :separation process) ---
    /** NPU graph cache dir + the app's native lib dir (QNN skel libs for the DSP). Once per process. */
    external fun setPaths(handle: Long, cacheDir: String, nativeLibDir: String)
    /** htdemucs parts manifest; [npuConfig] "" = CPU, else the plan from the NPU test. @return null or an error. */
    external fun loadModel(handle: Long, manifestPath: String, npuConfig: String): String?
    /** True if the loaded model really runs (partly) on the NPU. */
    external fun npuActive(handle: Long): Boolean
    /** inWav -> outDir/instrumental.wav + outDir/vocals.wav. @return null, "cancelled" or an error. */
    external fun separate(handle: Long, inWav: String, outDir: String, listener: ProgressListener?): String?
    external fun cancelSeparation(handle: Long)

    /** WAVs summed into [outPath] (the Mac's stems -> instrumental / original). Null or an error. */
    external fun mixWavs(paths: Array<String>, outPath: String): String?

    /** music.map (beats, levels, sections) from one mix + vocals ("" = none). Null or an error. */
    external fun buildMusicMap(mixWav: String, vocalsWav: String, outPath: String): String?

    // --- decoded audio in native memory (pcm_jni.cpp): no temp WAVs ---
    external fun pcmNew(): Long
    external fun pcmFree(pcm: Long)
    external fun pcmReserve(pcm: Long, frames: Long)
    /** Decoder output ([bytes] at [offset] of a direct buffer) appended. False: out of memory. */
    external fun pcmAppend(pcm: Long, buf: java.nio.ByteBuffer, offset: Int, bytes: Int, rate: Int, channels: Int, isFloat: Boolean): Boolean
    external fun pcmFrames(pcm: Long): Long
    external fun pcmRate(pcm: Long): Int
    /** Frames [from, from + count) as 16-bit stereo into a direct buffer. @return frames copied. */
    external fun pcmRead(pcm: Long, from: Long, count: Int, dst: java.nio.ByteBuffer): Int
    /** A small 16 kHz mono WAV for the lyrics recognizers. Null or an error. */
    external fun pcmWriteWav16kMono(pcm: Long, path: String): String?
    /** The song from memory: one Pcm per stem (copied). Null or an error. */
    external fun loadStemsPcm(handle: Long, pcms: LongArray): String?
    /** The song in memory -> [instrumental, vocals] (new Pcms, the caller's); music.map into [outDir]. Null: see lastError. */
    external fun separatePcm(handle: Long, pcm: Long, outDir: String, listener: ProgressListener?): LongArray?
    external fun lastError(handle: Long): String?
    /** music.map from a mix + vocals (0 = none) in memory. Null or an error. */
    external fun buildMusicMapPcm(mix: Long, vocals: Long, outPath: String): String?

    // --- whisper.cpp: word-timed lyrics (whisper_jni.cpp, from StemDJ) ---
    external fun whisperInit(modelPath: String): Long
    external fun whisperFree(ctx: Long)
    /** JSON [{"text", "words": [{"w", "s", "e"}]}] or null. Slow: background thread. */
    // --- SenseVoice-Small (sensevoice_jni.cpp): the same JSON as Whisper, much faster ---
    external fun senseVoiceInit(modelPath: String, tokensPath: String, threads: Int): Long
    external fun senseVoiceFree(handle: Long)
    external fun senseVoiceCancel()
    /** How far the running SenseVoice transcription is, 0..100. */
    external fun senseVoiceProgress(): Int
    /** UTF-8 JSON bytes (see whisperTranscribeWav), null on failure. */
    external fun senseVoiceTranscribeWav(handle: Long, wavPath: String, language: String?): ByteArray?

    /** Stops a whisperTranscribeWav running on another thread, or the next one (it returns null), until reset. */
    external fun whisperCancel()
    /** Lets transcriptions run again after whisperCancel(). */
    external fun whisperResetCancel()
    /** How far the running transcription is, 0..100. */
    external fun whisperProgress(): Int
    external fun whisperTranscribeWav(ctx: Long, wavPath: String, language: String?, threads: Int): String?

    // --- NPU test: only in the :npuprobe process (a DSP failure aborts the process) ---
    /** First line "RESULT npu=… load=… infer=…" or "RESULT error=…". */
    external fun probeNpu(handle: Long, manifestPath: String, config: String): String
    external fun probeTiny(handle: Long, modelPath: String): String
}
