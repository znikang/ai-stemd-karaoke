package com.znikang.karaoke

/**
 * Artist and title from a file name, for files without tags (YouTube → MP3).
 * Typical names:
 *   LUNA SEA - 「I for You」MV
 *   周杰倫 Jay Chou【告白氣球 Love Confession】Official MV
 *   YOASOBI「アイドル」 Official Music Video
 *   Ed Sheeran - Shape of You (Official Music Video)
 *   【MV】 Ado - うっせぇわ
 * Rules:
 *   - () [] ［］ groups are extras (MV, HD, movie theme…): dropped.
 *   - 【】「」『』《》〈〉 hold the title, unless only noise (【MV】, 【官方版】): dropped then.
 *   - noise words (Official Music Video, MV, Lyrics, HD, 官方, 完整版, 動態歌詞…) dropped.
 *   - "Artist - Title"; or "Artist【Title】": the bracketed part is the title.
 */
object TitleCleaner {
    private val noise = listOf(
        "official music video", "official lyric video", "official video", "official audio", "official mv",
        "music video", "lyric video", "lyrics video", "lyrics", "lyric", "audio", "video", "visualizer",
        "full version", "short version", "official", "m/v", "mv", "pv", "hd", "hq", "4k", "1080p", "720p",
        "官方高畫質", "官方高画質", "官方完整版", "官方版", "官方", "完整版", "高音質", "高畫質", "高画質", "動態歌詞",
        "动态歌词", "歌詞版", "歌词版", "歌詞", "歌词", "中日字幕", "中字", "字幕", "無損", "无损", "純享版",
    ).sortedByDescending { it.length }

    /** The title-ish brackets: content kept unless it is only noise. */
    private val titleBrackets = mapOf('【' to '】', '「' to '」', '『' to '』', '《' to '》', '〈' to '〉')
    private val dropBrackets = mapOf('(' to ')', '[' to ']', '（' to '）', '［' to '］')

    fun tags(fileName: String, durationSec: Double = 0.0): SongTags {
        var s = fileName.substringBeforeLast('.').replace('_', ' ').replace('　', ' ')
        s = s.replace(Regex("""^\d{1,3}[\s._-]+"""), "")  // "01 - " track numbers
        // () [] groups: extras.
        for ((o, c) in dropBrackets) s = s.replace(Regex(Regex.escape("$o") + "[^" + Regex.escape("$c") + "]*" + Regex.escape("$c")), " ")
        // Title brackets: remember the first meaningful one, drop the noise ones.
        var bracketTitle: String? = null
        for ((o, c) in titleBrackets) {
            s = Regex(Regex.escape("$o") + "([^" + Regex.escape("$c") + "]*)" + Regex.escape("$c")).replace(s) { m ->
                val inner = clean(m.groupValues[1])
                if (inner.isEmpty()) " " else {
                    if (bracketTitle == null) bracketTitle = inner
                    " \u0001$inner\u0002 "
                }
            }
        }
        s = s.replace('|', ' ')
        val dash = Regex("""\s+[-–—~]\s+|\s*[-–—]\s*(?=[「『《〈\u0001])""")
        val parts = s.split(dash, limit = 2).map { strip(it) }.filter { it.isNotEmpty() }
        val (artist, title) = when {
            parts.size == 2 -> parts[0] to parts[1]
            bracketTitle != null -> strip(s.replace(Regex("\u0001[^\u0002]*\u0002"), " ")) to bracketTitle!!
            else -> "" to strip(s)
        }
        return SongTags(title.ifEmpty { strip(s) }, artist, "", durationSec)
    }

    /**
     * The tags to search lyrics with: the file's own tags when they look real
     * (an artist and a clean title), otherwise what the file name says.
     */
    fun best(read: SongTags, fileName: String): SongTags {
        val base = fileName.substringBeforeLast('.')
        val looksReal = read.artist.isNotBlank() && read.title.isNotBlank() && read.title != base &&
            clean(read.title) == read.title.trim()
        if (looksReal) return read
        val fromName = tags(fileName, read.durationSec)
        return fromName.copy(album = read.album)
    }

    /** Free text for a search: "artist title". */
    fun query(t: SongTags): String = listOf(t.artist, t.title).filter { it.isNotBlank() }.joinToString(" ")

    /** Noise words out, spaces tidied. */
    private fun clean(x: String): String {
        var r = " $x "
        for (w in noise) {
            val latin = w.first().code < 0x2E80
            r = if (latin) r.replace(Regex("(?i)(?<![\\p{L}\\p{N}])" + Regex.escape(w) + "(?![\\p{L}\\p{N}])"), " ")
                else r.replace(w, " ")
        }
        return r.replace(Regex("\\s+"), " ").trim().trim('-', '–', '—', '~', '/', ':', '·').trim()
    }

    private fun strip(x: String) = clean(x.replace('\u0001', ' ').replace('\u0002', ' '))
}
