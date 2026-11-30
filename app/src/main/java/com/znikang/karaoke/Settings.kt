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

    /** The plan to separate with now: "" = CPU. */
    fun separationConfig(c: Context): String = npuConfig(c)?.takeIf { useNpu(c) } ?: ""
}
