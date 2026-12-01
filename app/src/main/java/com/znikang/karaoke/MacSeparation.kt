package com.znikang.karaoke

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Songs separated by StemDJ for Mac (MacClient): what it sends — two AAC files
 * (instrumental, vocals), or six WAV stems from an older Mac — becomes the
 * same files a phone separation makes, vocals.wav and instrumental.wav, so the
 * rest of the app can't tell the difference.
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
        stemDir(c, key).listFiles { f -> f.name.endsWith(".wav") || f.name.endsWith(".m4a") }?.sumOf { it.length() } ?: 0L

    /** Where MacClient downloads the stems of [key]. */
    fun stemDir(c: Context, key: String) = File(Songs.dir(c, key), "mac_stems")

    /**
     * What the Mac sent in [stemDir] -> the song's instrumental.m4a and
     * vocals.m4a: its two AAC files as they are, or (an older Mac) its six WAV stems
     * with every one but the vocals mixed, then encoded. The music map and the
     * singing activity are worked out from the WAVs on the way; the download is
     * deleted. Returns the Mac's job id (for its lyrics). Blocking: Dispatchers.IO.
     */
    fun finish(c: Context, key: String): String {
        val dir = stemDir(c, key)
        val id = File(dir, "mac_id").takeIf { it.isFile }?.readText()?.trim().orEmpty()
        val instAac = File(dir, "instrumental.m4a")
        val vocAac = File(dir, "vocals.m4a")
        if (instAac.isFile && vocAac.isFile) {
            fun keep(from: File, to: File) { if (!from.renameTo(to)) { from.copyTo(to, overwrite = true); from.delete() } }
            for (n in listOf("instrumental", "vocals")) for (e in listOf("m4a", "mp3", "wav")) File(Songs.dir(c, key), "$n.$e").delete()
            keep(instAac, File(Songs.dir(c, key), "instrumental.m4a"))
            keep(vocAac, File(Songs.dir(c, key), "vocals.m4a"))
        } else {
            val stems = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }?.sortedBy { it.name }.orEmpty()
            val vocals = stems.firstOrNull { it.name == "vocals.wav" } ?: throw IOException("Mac 沒有給人聲軌")
            val others = stems.filter { it != vocals }
            if (others.isEmpty()) throw IOException("Mac 沒有給伴奏的軌")
            val inst = Songs.instrumental(c, key)
            val tmp = File(inst.parentFile, inst.name + ".part")
            NativeBridge.mixWavs(others.map { it.path }.toTypedArray(), tmp.path)?.let { throw IOException(it) }
            if (!tmp.renameTo(inst)) throw IOException("存不了伴奏")
            val voc = Songs.vocals(c, key)
            if (!vocals.renameTo(voc)) vocals.copyTo(voc, overwrite = true)
        }
        dir.deleteRecursively()
        // Beats / levels / sections and where the singing is, from WAVs (decoded for this if need be).
        File(Songs.dir(c, key), "vocal.act").delete()
        File(Songs.dir(c, key), "vocal.pitch").delete()  // 音準評分's tune: from these vocals next time
        val i = Songs.wav(c, key, Songs.Part.INSTRUMENTAL)
        val v = Songs.wav(c, key, Songs.Part.VOCALS)
        try {
            if (i != null && v != null) {
                NativeBridge.buildMusicMap(i.file.path, v.file.path, MusicMap.file(Songs.dir(c, key)).path)
                VocalActivity.load(c, key, v.file)
            }
        } finally {
            i?.done(); v?.done()
        }
        Songs.compress(c, key)  // the WAVs of an older Mac's stems -> AAC (nothing to do otherwise)
        return id
    }
}
