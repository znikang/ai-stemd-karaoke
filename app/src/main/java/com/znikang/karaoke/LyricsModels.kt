package com.znikang.karaoke

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The speech recognizers 對歌詞時間 can use on the phone (設定 → 歌詞辨識模型),
 * to compare on real songs: Whisper in three sizes (whisper.cpp) and SenseVoice
 * (sensevoice.cpp: one pass per chunk instead of token by token, much faster;
 * Chinese / English / Japanese / Korean / Cantonese only).
 */
enum class LyricsModel(val label: String, val note: String, val sizeMb: Int) {
    // Whisper small / base were dropped (worse than both in every comparison).
    // SenseVoice first and the default: in the Mac's 模型比較 runs it was the most accurate
    // on average and by far the fastest; Whisper turbo for other languages.
    SENSEVOICE("SenseVoice small", "推薦：中英日韓粵最準又最快；其他語言聽不懂", 240),
    WHISPER_TURBO("Whisper large-v3-turbo", "什麼語言都聽得懂，手機上很慢（長的歌可能要二十分鐘以上）", 550);

    /** A recognizer for PhoneLyrics. */
    fun asr(c: Context): PhoneLyrics.Asr = when (this) {
        WHISPER_TURBO -> WhisperAsr(c, this, "ggml-large-v3-turbo-q5_0.bin")
        SENSEVOICE -> SenseVoiceAsr(c, this)
    }

    /** Its files are on the phone already. */
    fun downloaded(c: Context) = asr(c).ready

    /** Deletes its files (space back). */
    fun delete(c: Context) {
        when (this) {
            SENSEVOICE -> SenseVoiceAsr.dir(c).deleteRecursively()
            else -> (asr(c) as WhisperAsr).file.delete()
        }
    }

    companion object {
        /** Frees the files of the dropped Whisper small / base (about 250 MB). */
        fun removeDropped(c: Context) {
            val dir = File(c.filesDir, "whisper")
            for (n in listOf("ggml-small-q5_1.bin", "ggml-base-q5_1.bin")) File(dir, n).delete()
        }

        fun of(name: String?) = entries.firstOrNull { it.name == name } ?: SENSEVOICE
    }
}

private fun threads() = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)

/** GET [url] into [out] (via a .part file), progress 0..1. */
private fun fetch(url: String, out: File, onProgress: (Float) -> Unit) {
    val tmp = File(out.path + ".part")
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 15_000
    c.readTimeout = 60_000
    c.instanceFollowRedirects = true
    try {
        if (c.responseCode != 200) throw IOException("下載模型失敗（HTTP ${c.responseCode}）")
        val total = c.contentLengthLong
        c.inputStream.use { input -> copy(input, tmp, total, onProgress) }
    } finally {
        c.disconnect()
    }
    if (!tmp.renameTo(out)) throw IOException("存不了模型")
}

private fun copy(input: InputStream, to: File, total: Long, onProgress: (Float) -> Unit) {
    to.outputStream().use { out ->
        val buf = ByteArray(256 * 1024)
        var got = 0L
        var last = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            got += n
            if (total > 0 && got - last > 4_000_000) { last = got; onProgress(got.toFloat() / total) }
        }
    }
}

/** whisper.cpp with one of the ggml models (the turbo one is the file PhoneLyrics has always used). */
private class WhisperAsr(c: Context, private val model: LyricsModel, fileName: String) : PhoneLyrics.Asr {
    val file = File(File(c.filesDir, "whisper").apply { mkdirs() }, fileName)
    private val url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$fileName"
    private var ctx = 0L

    override val label get() = model.label
    override val sizeMb get() = model.sizeMb
    override val ready get() = file.length() > model.sizeMb * 1_000_000L / 2

    override fun download(onProgress: (Float) -> Unit) = fetch(url, file, onProgress)

    override fun transcribe(wav: File, language: String?): String {
        if (ctx == 0L) {
            ctx = NativeBridge.whisperInit(file.path)
            if (ctx == 0L) throw IOException("${model.label} 模型載入失敗")
        }
        return NativeBridge.whisperTranscribeWav(ctx, wav.path, language, threads()) ?: throw IOException("${model.label} 聽寫失敗")
    }

    override fun release() {
        if (ctx != 0L) NativeBridge.whisperFree(ctx)
        ctx = 0L
    }

    override fun progress() = NativeBridge.whisperProgress()
}

/** SenseVoice-Small, the sherpa-onnx int8 export (unpacked from its release archive). */
private class SenseVoiceAsr(private val c: Context, private val model: LyricsModel) : PhoneLyrics.Asr {
    private val modelFile get() = File(dir(c), "model.int8.onnx")
    private val tokensFile get() = File(dir(c), "tokens.txt")
    private var handle = 0L

    override val label get() = model.label
    override val sizeMb get() = model.sizeMb
    override val ready get() = modelFile.length() > 100_000_000 && tokensFile.length() > 100_000

    /** The official archive (GitHub, ~160 MB): only the model and its tokens are kept. */
    override fun download(onProgress: (Float) -> Unit) {
        val d = dir(c).apply { mkdirs() }
        val c0 = URL(ARCHIVE).openConnection() as HttpURLConnection
        c0.connectTimeout = 15_000
        c0.readTimeout = 60_000
        c0.instanceFollowRedirects = true
        try {
            if (c0.responseCode != 200) throw IOException("下載 SenseVoice 失敗（HTTP ${c0.responseCode}）")
            val total = c0.contentLengthLong
            var got = 0L
            var last = 0L
            val counting = object : java.io.FilterInputStream(c0.inputStream) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                    if (it > 0) {
                        got += it
                        if (total > 0 && got - last > 4_000_000) { last = got; onProgress(got.toFloat() / total) }
                    }
                }
            }
            TarArchiveInputStream(BZip2CompressorInputStream(counting.buffered(1 shl 16))).use { tar ->
                while (true) {
                    val e = tar.nextEntry ?: break
                    val name = e.name.substringAfterLast('/')
                    if (name != "model.int8.onnx" && name != "tokens.txt") continue
                    val part = File(d, "$name.part")
                    part.outputStream().use { tar.copyTo(it, 256 * 1024) }
                    if (!part.renameTo(File(d, name))) throw IOException("存不了 SenseVoice")
                }
            }
        } finally {
            c0.disconnect()
        }
        if (!ready) throw IOException("SenseVoice 檔案不完整")
    }

    override fun transcribe(wav: File, language: String?): String {
        if (handle == 0L) {
            handle = NativeBridge.senseVoiceInit(modelFile.path, tokensFile.path, threads())
            if (handle == 0L) throw IOException("SenseVoice 模型載入失敗")
        }
        val lang = language?.takeIf { it in setOf("zh", "en", "ja", "ko", "yue") } ?: ""
        val bytes = NativeBridge.senseVoiceTranscribeWav(handle, wav.path, lang) ?: throw IOException("SenseVoice 聽寫失敗")
        return String(bytes, Charsets.UTF_8)
    }

    override fun release() {
        if (handle != 0L) NativeBridge.senseVoiceFree(handle)
        handle = 0L
    }

    override fun progress() = NativeBridge.senseVoiceProgress()

    companion object {
        private const val ARCHIVE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
        fun dir(c: Context) = File(c.filesDir, "sensevoice")
    }
}
