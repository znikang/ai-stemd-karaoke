package com.znikang.karaoke

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/** A song in the library (曲庫). [lyrics]: see [Songs.LYRICS_NONE] etc. */
data class Song(val key: String, val title: String, val added: Long, val separated: Boolean, val lyrics: Int = Songs.LYRICS_NONE)

/**
 * Where things live on disk:
 *   files/songs/<key>/original.wav      the decoded song
 *   files/songs/<key>/instrumental.wav  伴奏 (drums + bass + other)
 *   files/songs/<key>/vocals.wav        人聲
 *   files/songs/<key>/meta.json         title, when it was added
 *   files/models/htdemucs*              the model, copied out of the APK once
 */
object Songs {
    const val LYRICS_NOT_FOUND = -1  // looked, none found or heard (lyrics.none)
    const val LYRICS_NONE = 0        // none yet
    const val LYRICS_LINES = 1       // line timing (LRCLIB)
    const val LYRICS_WORDS = 2       // word timing (Whisper on the vocals)

    fun root(c: Context) = File(c.filesDir, "songs").apply { mkdirs() }
    fun dir(c: Context, key: String) = File(root(c), key).apply { mkdirs() }
    fun original(c: Context, key: String) = File(dir(c, key), "original.wav")
    fun instrumental(c: Context, key: String) = File(dir(c, key), "instrumental.wav")
    fun vocals(c: Context, key: String) = File(dir(c, key), "vocals.wav")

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

    /** Every song with a decoded original, newest first. */
    fun list(c: Context): List<Song> =
        (root(c).listFiles()?.filter { it.isDirectory && File(it, "original.wav").length() > 1024 } ?: emptyList())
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
        instrumental(c, key).length() > 44 && vocals(c, key).length() > 44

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
