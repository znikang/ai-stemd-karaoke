package com.znikang.karaoke

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color

/** 字幕 colours: [rest] not sung yet, [sung] the fill (and the countdown dots). */
data class SubtitleTheme(val name: String, val rest: Color, val sung: Color)

val SUBTITLE_THEMES = listOf(
    SubtitleTheme("粉紅", Color(0xFFE9EBEE), Color(0xFFFF4F8B)),
    SubtitleTheme("天藍", Color(0xFFE9EBEE), Color(0xFF41B6FF)),
    SubtitleTheme("金黃", Color(0xFFE9EBEE), Color(0xFFFFC93C)),
    SubtitleTheme("翠綠", Color(0xFFE9EBEE), Color(0xFF3DDC84)),
    SubtitleTheme("經典", Color(0xFFFFF3C4), Color(0xFFFF4B3E)),
)

/** 字幕 size steps (times the automatic size; a line still never runs off the screen). */
val SUBTITLE_SIZES = listOf("小" to 0.8f, "中" to 1.0f, "大" to 1.2f, "特大" to 1.45f)

data class SubtitleStyle(val scale: Float = 1.0f, val theme: SubtitleTheme = SUBTITLE_THEMES[0])

/** The style the stage draws with (set by KaraokeApp from 設定). */
val LocalSubtitle = compositionLocalOf { SubtitleStyle() }
