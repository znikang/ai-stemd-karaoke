package com.znikang.karaoke

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/** A song in the library (曲庫). [lyrics]: see [Songs.LYRICS_NONE] etc. */
data class Song(val key: String, val title: String, val added: Long, val separated: Boolean, val lyrics: Int = Songs.LYRICS_NONE)

/**
 * Where things live on disk — compressed only (AAC, or the file as it was added):
 *   files/songs/<key>/source.<ext>      the song as added (an MP3 / M4A as it is; a WAV / FLAC encoded to source.m4a)
 *   files/songs/<key>/instrumental.m4a  伴奏 (AAC 256 kbps)
 *   files/songs/<key>/vocals.m4a        人聲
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
    /** What is kept: AAC (.m4a); an .mp3 from an earlier build is read too. */
    private fun kept(c: Context, key: String, name: String): File =
        listOf("m4a", "mp3").map { File(dir(c, key), "$name.$it") }.firstOrNull { it.isFile } ?: File(dir(c, key), "$name.m4a")
    fun instrumentalKept(c: Context, key: String) = kept(c, key, "instrumental")
    fun vocalsKept(c: Context, key: String) = kept(c, key, "vocals")
    fun source(c: Context, key: String): File? =
        dir(c, key).listFiles { f -> f.isFile && f.name.startsWith("source.") && !f.name.endsWith(".part") }?.firstOrNull()

    const val BITRATE = 256_000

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
                return instrumentalKept(c, key).takeIf { it.isFile }?.let { decode(c, it, key, part) }
            }
            Part.VOCALS -> {
                vocals(c, key).takeIf { it.length() > 44 }?.let { return Wav(it, false) }
                return vocalsKept(c, key).takeIf { it.isFile }?.let { decode(c, it, key, part) }
            }
        }
    }

    /**
     * [part] of [key] decoded into memory (no WAV): the kept AAC (or an older version's
     * WAV), the added file for ORIGINAL. Null if the song has no such file. Blocking.
     */
    fun pcm(c: Context, key: String, part: Part): Pcm? {
        val f = when (part) {
            Part.ORIGINAL -> source(c, key) ?: original(c, key).takeIf { it.length() > 1024 }
            Part.INSTRUMENTAL -> instrumental(c, key).takeIf { it.length() > 44 } ?: instrumentalKept(c, key).takeIf { it.isFile }
            Part.VOCALS -> vocals(c, key).takeIf { it.length() > 44 } ?: vocalsKept(c, key).takeIf { it.isFile }
        } ?: return null
        return AudioDecoder.decodeToPcm(c, f)
    }

    /**
     * What the lyrics recognizers listen to: a small 16 kHz mono WAV in the cache (~2 MB a
     * minute) from [vocals] if given, else the kept vocals (or the original) decoded for it.
     */
    fun lyricsWav(c: Context, key: String, vocals: Pcm? = null): Wav? {
        val p = vocals ?: pcm(c, key, Part.VOCALS) ?: pcm(c, key, Part.ORIGINAL) ?: return null
        try {
            val out = tempWav(c, key, Part.VOCALS)
            NativeBridge.pcmWriteWav16kMono(p.handle, out.path)?.let { out.delete(); error(it) }
            return Wav(out, temp = true)
        } finally {
            if (vocals == null) p.close()
        }
    }

    /**
     * Every WAV of [key] encoded to AAC (.m4a) and deleted (instrumental, vocals;
     * an older version's original.wav -> source.m4a). Blocking, seconds per file.
     */
    fun compress(c: Context, key: String) {
        fun enc(wav: File, out: File) {
            if (wav.length() <= 44) return
            AacFile.encodeWav(wav, out, BITRATE)
            wav.delete()
        }
        enc(instrumental(c, key), File(dir(c, key), "instrumental.m4a"))
        enc(vocals(c, key), File(dir(c, key), "vocals.m4a"))
        if (source(c, key) == null) enc(original(c, key), File(dir(c, key), "source.m4a")) else original(c, key).delete()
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
        (instrumentalKept(c, key).isFile || instrumental(c, key).length() > 44) &&
            (vocalsKept(c, key).isFile || vocals(c, key).length() > 44)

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
