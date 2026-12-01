package com.znikang.karaoke

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Songs separated by StemDJ for Mac (MacClient): its six BS-RoFormer SW
 * stems become the same files a phone separation makes — vocals.wav and
 * instrumental.wav (every other stem mixed) — so the rest of the app can't
 * tell the difference.
 */
object MacSeparation {
    /** Songs on their way through the Mac (main process): the separation watchdog leaves them alone. */
    val active: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Times the phases of one Mac job from MacClient's stage texts, for a line
     * like 「上傳 42 MB 3 秒（14 MB/s）· Mac 分軌 85 秒 · 下載 254 MB 18 秒（14 MB/s）」.
     */
    class Timing {
        private val start = LinkedHashMap<String, Long>()
        private val bytes = HashMap<String, Long>()
        private fun now() = android.os.SystemClock.elapsedRealtime()
        fun stage(text: String) {
            val phase = when {
                text.startsWith("上傳") -> "上傳"
                text.startsWith("Mac 排隊") -> "Mac 排隊"
                text.startsWith("Mac 分軌") -> "Mac 分軌"
                text.startsWith("下載") -> "下載"
                else -> return
            }
            mark(phase)
        }
        fun mark(phase: String) { if (phase !in start) start[phase] = now() }
        fun bytes(phase: String, n: Long) { bytes[phase] = n }
        fun summary(): String {
            val keys = start.keys.toList()
            val end = now()
            return keys.mapIndexed { i, k ->
                val ms = (if (i + 1 < keys.size) start.getValue(keys[i + 1]) else end) - start.getValue(k)
                val b = bytes[k]
                if (b != null && b > 0) {
                    val mb = b / 1e6
                    "%s %.0f MB %.0f 秒（%.1f MB/s）".format(k, mb, ms / 1000.0, mb / (ms.coerceAtLeast(1) / 1000.0))
                } else "%s %.0f 秒".format(k, ms / 1000.0)
            }.joinToString(" · ")
        }
    }

    /** Bytes of the stems downloaded into [stemDir]. */
    fun stemBytes(c: Context, key: String): Long =
        stemDir(c, key).listFiles { f -> f.name.endsWith(".wav") }?.sumOf { it.length() } ?: 0L

    /** Where MacClient downloads the stems of [key]. */
    fun stemDir(c: Context, key: String) = File(Songs.dir(c, key), "mac_stems")

    /**
     * The Mac's stems in [stemDir] -> the song's files; [withOriginal] also
     * writes original.wav (all stems mixed) for songs that only exist on the Mac.
     * Then the music map (background) and the stems are deleted. Returns the
     * Mac's job id (for its lyrics). Blocking: call from Dispatchers.IO.
     */
    fun finish(c: Context, key: String, withOriginal: Boolean): String {
        val dir = stemDir(c, key)
        val stems = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }?.sortedBy { it.name }.orEmpty()
        val vocals = stems.firstOrNull { it.name == "vocals.wav" } ?: throw IOException("Mac 沒有給人聲軌")
        val others = stems.filter { it != vocals }
        if (others.isEmpty()) throw IOException("Mac 沒有給伴奏的軌")
        val id = File(dir, "mac_id").takeIf { it.isFile }?.readText()?.trim().orEmpty()

        fun mix(inputs: List<File>, target: File) {
            val tmp = File(target.parentFile, target.name + ".part")
            NativeBridge.mixWavs(inputs.map { it.path }.toTypedArray(), tmp.path)?.let { throw IOException(it) }
            if (!tmp.renameTo(target)) throw IOException("存不了 ${target.name}")
        }
        if (withOriginal) mix(stems, Songs.original(c, key))
        mix(others, Songs.instrumental(c, key))
        val v = Songs.vocals(c, key)
        if (!vocals.renameTo(v)) vocals.copyTo(v, overwrite = true)
        File(Songs.dir(c, key), "vocal.act").delete()
        // Beats, levels and sections for the background, from what we now have.
        NativeBridge.buildMusicMap(Songs.instrumental(c, key).path, v.path, MusicMap.file(Songs.dir(c, key)).path)
        dir.deleteRecursively()
        return id
    }
}
