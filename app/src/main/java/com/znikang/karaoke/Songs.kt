package com.znikang.karaoke

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/** A song in the library (曲庫). [lyrics]: see [Songs.LYRICS_NONE] etc. */
data class Song(val key: String, val title: String, val added: Long, val separated: Boolean, val lyrics: Int = Songs.LYRICS_NONE)

/**
 * Where things live on disk — compressed only (MP3, or the file as it was added):
 *   files/songs/<key>/source.<ext>      the song as added (an MP3 as it is; a WAV / FLAC encoded to source.mp3)
 *   files/songs/<key>/instrumental.mp3  伴奏
 *   files/songs/<key>/vocals.mp3        人聲
 *   files/songs/<key>/meta.json         title, when it was added
 *   files/models/htdemucs*              the model, copied out of the APK once
 * WAVs exist only for a moment: decoded into cache/wav to be read (see [wav]),
 * or just separated before they are encoded ([compress]). Songs from older
 * versions (original.wav, instrumental.wav, vocals.wav) are still read, and
 * compressed in the background.
 */
object Songs {
    const val LYRICS_NOT_FOUND = -1  // looked, none found or heard (lyrics.none)
    const val LYRICS_NONE = 0        // none yet
    const val LYRICS_LINES = 1       // line timing (LRCLIB)
    const val LYRICS_WORDS = 2       // word timing (Whisper on the vocals)

    fun root(c: Context) = File(c.filesDir, "songs").apply { mkdirs() }
    fun dir(c: Context, key: String) = File(root(c), key).apply { mkdirs() }
    /** WAVs: older versions' files, and a separation's output until [compress]. */
    fun original(c: Context, key: String) = File(dir(c, key), "original.wav")
    fun instrumental(c: Context, key: String) = File(dir(c, key), "instrumental.wav")
    fun vocals(c: Context, key: String) = File(dir(c, key), "vocals.wav")
    /** What is kept. */
    fun instrumentalMp3(c: Context, key: String) = File(dir(c, key), "instrumental.mp3")
    fun vocalsMp3(c: Context, key: String) = File(dir(c, key), "vocals.mp3")
    fun source(c: Context, key: String): File? =
        dir(c, key).listFiles { f -> f.isFile && f.name.startsWith("source.") && !f.name.endsWith(".part") }?.firstOrNull()

    const val KBPS = 256

    /** A part of a song as a WAV to read now; [done] deletes it if it was decoded just for this. */
    class Wav(val file: File, private val temp: Boolean) {
        fun done() { if (temp) file.delete() }
    }

    enum class Part { ORIGINAL, INSTRUMENTAL, VOCALS }

    private fun tempWav(c: Context, key: String, part: Part) =
        File(File(c.cacheDir, "wav").apply { mkdirs() }, "$key-${part.name.lowercase()}-${System.nanoTime()}.wav")

    private fun decode(c: Context, from: File, key: String, part: Part): Wav {
        val out = tempWav(c, key, part)
        try {
            AudioDecoder.decodeToWav(c, android.net.Uri.fromFile(from), out)
        } catch (e: Exception) {
            out.delete()
            throw e
        }
        return Wav(out, temp = true)
    }

    /**
     * [part] of [key] as a WAV: the WAV if there is one, else its MP3 (or the
     * added file) decoded into the cache. ORIGINAL of a song kept only as its
     * two stems: both mixed. Null if the song has no such part. Blocking.
     */
    fun wav(c: Context, key: String, part: Part): Wav? {
        when (part) {
            Part.ORIGINAL -> {
                original(c, key).takeIf { it.length() > 1024 }?.let { return Wav(it, false) }
                source(c, key)?.let { return decode(c, it, key, part) }
                if (!isSeparated(c, key)) return null
                val i = wav(c, key, Part.INSTRUMENTAL) ?: return null
                val v = wav(c, key, Part.VOCALS) ?: run { i.done(); return null }
                val out = tempWav(c, key, part)
                try {
                    NativeBridge.mixWavs(arrayOf(i.file.path, v.file.path), out.path)?.let { error(it) }
                } finally {
                    i.done(); v.done()
                }
                return Wav(out, temp = true)
            }
            Part.INSTRUMENTAL -> {
                instrumental(c, key).takeIf { it.length() > 44 }?.let { return Wav(it, false) }
                return instrumentalMp3(c, key).takeIf { it.isFile }?.let { decode(c, it, key, part) }
            }
            Part.VOCALS -> {
                vocals(c, key).takeIf { it.length() > 44 }?.let { return Wav(it, false) }
                return vocalsMp3(c, key).takeIf { it.isFile }?.let { decode(c, it, key, part) }
            }
        }
    }

    /**
     * Every WAV of [key] encoded to MP3 and deleted (instrumental, vocals;
     * an older version's original.wav -> source.mp3). Blocking, seconds per file.
     */
    fun compress(c: Context, key: String) {
        fun enc(wav: File, mp3: File) {
            if (wav.length() <= 44) return
            NativeBridge.encodeMp3(wav.path, mp3.path, KBPS)?.let { error(it) }
            wav.delete()
        }
        enc(instrumental(c, key), instrumentalMp3(c, key))
        enc(vocals(c, key), vocalsMp3(c, key))
        if (source(c, key) == null) enc(original(c, key), File(dir(c, key), "source.mp3")) else original(c, key).delete()
    }

    /** WAVs decoded for reading that were left behind (a crash): gone after an hour. */
    fun cleanCache(c: Context) {
        val old = System.currentTimeMillis() - 3_600_000
        File(c.cacheDir, "wav").listFiles()?.forEach { if (it.lastModified() < old) it.delete() }
    }

    /** Folder name of a song: its file name and size (the same file picked again is the same song). */
    fun keyFor(fileName: String, size: Long): String =
        fileName.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]+"), "_").take(60) + "_" + size

    /** Written once Whisper has timed (or tried to time) the song's lyrics. */
    fun whisperTriedMark(c: Context, key: String) = File(dir(c, key), "lyrics.timed")

    /** Written when no lyrics could be found or heard (e.g. an instrumental). */
    fun noLyricsMark(c: Context, key: String) = File(dir(c, key), "lyrics.none")

    fun saveMeta(c: Context, key: String, title: String) {
        val f = File(dir(c, key), "meta.json")
        val added = runCatching { JSONObject(f.readText()).optLong("added") }.getOrNull()?.takeIf { it > 0 }
            ?: System.currentTimeMillis()
        f.writeText(JSONObject().put("title", title).put("added", added).toString())
    }

    /** The song itself (added file, or an older version's original.wav) is here. */
    fun hasOriginal(c: Context, key: String) = source(c, key) != null || original(c, key).length() > 1024

    /** A song we have: its original, or its two stems (songs downloaded from the Mac have only those). */
    fun exists(c: Context, key: String) = hasOriginal(c, key) || isSeparated(c, key)

    /** Every song, newest first. */
    fun list(c: Context): List<Song> =
        (root(c).listFiles()?.filter { it.isDirectory && exists(c, it.name) } ?: emptyList())
            .map { d ->
                val meta = runCatching { JSONObject(File(d, "meta.json").readText()) }.getOrNull()
                Song(
                    key = d.name,
                    title = meta?.optString("title")?.takeIf { it.isNotBlank() } ?: d.name.substringBeforeLast('_'),
                    added = meta?.optLong("added")?.takeIf { it > 0 } ?: d.lastModified(),
                    separated = isSeparated(c, d.name),
                    lyrics = lyricsLevel(d),
                )
            }
            .sortedByDescending { it.added }

    private fun lyricsLevel(d: File): Int {
        val f = File(d, "lyrics.json")
        if (!f.isFile) return if (File(d, "lyrics.none").exists()) LYRICS_NOT_FOUND else LYRICS_NONE
        // SongLyrics.toJson writes "words" only when there is word timing.
        val words = f.readText().contains("\"words\"")
        return if (words) LYRICS_WORDS else LYRICS_LINES
    }

    fun delete(c: Context, key: String) {
        File(root(c), key).deleteRecursively()
    }

    fun isSeparated(c: Context, key: String) =
        (instrumentalMp3(c, key).isFile || instrumental(c, key).length() > 44) &&
            (vocalsMp3(c, key).isFile || vocals(c, key).length() > 44)

    /** htdemucs parts manifest + parts, copied from assets on first use (or when changed). Blocking. */
    fun ensureModel(c: Context): File {
        val manifest = ensureAsset(c, "htdemucs_parts.txt")
        manifest.readLines().filter { it.startsWith("part ") }.forEach { ensureAsset(c, it.removePrefix("part ").trim()) }
        return manifest
    }

    fun ensureAsset(c: Context, asset: String): File {
        val dir = File(c.filesDir, "models").apply { mkdirs() }
        val target = File(dir, asset)
        val expected = try {
            c.assets.openFd(asset).use { it.length }
        } catch (e: FileNotFoundException) {
            throw IllegalStateException("APK 裡沒有分離模型 $asset（用 build_local.sh 建置會自動下載）")
        }
        if (target.isFile && target.length() == expected) return target
        val tmp = File(dir, "$asset.tmp")
        c.assets.open(asset).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
        if (!tmp.renameTo(target)) throw IllegalStateException("無法寫入模型檔")
        return target
    }
}
