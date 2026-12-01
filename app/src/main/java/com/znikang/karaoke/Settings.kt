package com.znikang.karaoke

import android.content.Context

object Settings {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Hybrid NPU/CPU plan saved by the NPU test ("<QNN options>;stemdj_npu_parts=…"), or null. */
    fun npuConfig(c: Context): String? = prefs(c).getString("npuConfig", null)
    fun setNpuConfig(c: Context, v: String?) = prefs(c).edit().putString("npuConfig", v).apply()

    /** Per-part test results "<nParts>:<ok parts>": slow to get, so reused by the next test. */
    fun npuParts(c: Context): String? = prefs(c).getString("npuParts", null)
    fun setNpuParts(c: Context, v: String?) = prefs(c).edit().putString("npuParts", v).apply()

    /** Separate with the NPU plan (when there is one). Turned off by itself if it crashes. */
    fun useNpu(c: Context): Boolean = prefs(c).getBoolean("useNpu", true)
    fun setUseNpu(c: Context, v: Boolean) = prefs(c).edit().putBoolean("useNpu", v).apply()

    /** What the last NPU test measured, shown in 設定. */
    fun npuSummary(c: Context): String? = prefs(c).getString("npuSummary", null)
    fun setNpuSummary(c: Context, v: String?) = prefs(c).edit().putString("npuSummary", v).apply()

    /** 字幕: size (times the automatic size) and colour theme (index in SUBTITLE_THEMES). */
    fun subtitleScale(c: Context): Float = prefs(c).getFloat("subtitleScale", 1.0f)
    fun setSubtitleScale(c: Context, v: Float) = prefs(c).edit().putFloat("subtitleScale", v).apply()
    fun subtitleTheme(c: Context): Int = prefs(c).getInt("subtitleTheme", 0)
    fun setSubtitleTheme(c: Context, v: Int) = prefs(c).edit().putInt("subtitleTheme", v).apply()

    /** 預設背景 (songs without their own). */
    fun bgTheme(c: Context): BgTheme =
        prefs(c).getString("bgTheme", null)?.let { n -> BgTheme.entries.firstOrNull { it.name == n } } ?: BgTheme.AUTO
    fun setBgTheme(c: Context, t: BgTheme) = prefs(c).edit().putString("bgTheme", t.name).apply()

    /** 新加入的歌交給 Mac 分離 (when one is paired; falls back to the phone when it can't be reached). */
    fun useMac(c: Context): Boolean = prefs(c).getBoolean("useMac", false)
    fun setUseMac(c: Context, on: Boolean) = prefs(c).edit().putBoolean("useMac", on).apply()

    /** 隨音樂: how much the background follows the beats and the stems (0 = 關, 0.5 = 柔和, 1 = 熱鬧). */
    fun bgMusic(c: Context): Float = prefs(c).getFloat("bgMusic", 1f)
    fun setBgMusic(c: Context, v: Float) = prefs(c).edit().putFloat("bgMusic", v).apply()

    /** 音準評分: the phone's mic listens to the room's singing (needs the mic permission). */
    fun scoring(c: Context): Boolean = prefs(c).getBoolean("scoring", false)

    /** 歌詞辨識模型 (LyricsModel's name): what 對歌詞時間 listens with. */
    fun lyricsModel(c: Context): String = prefs(c).getString("lyricsModel", LyricsModel.WHISPER_TURBO.name)!!
    fun setLyricsModel(c: Context, name: String) = prefs(c).edit().putString("lyricsModel", name).apply()
    fun setScoring(c: Context, on: Boolean) = prefs(c).edit().putBoolean("scoring", on).apply()

    /** The plan to separate with now: "" = CPU. */
    fun separationConfig(c: Context): String = npuConfig(c)?.takeIf { useNpu(c) } ?: ""
}
