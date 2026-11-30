package com.znikang.karaoke

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class NpuTestState(
    val running: Boolean = false,
    val step: String = "",
    val lines: List<String> = emptyList(),
    val ok: Boolean? = null,
)

/**
 * "測試 NPU", every step in the isolated :npuprobe process (as in StemDJ):
 *  1. tiny model: is the NPU reachable at all?
 *  2. each part of the split model: which parts the NPU can compile (cached).
 *     Slow (minutes per part), so the result is kept; the Galaxy Z Fold 8's
 *     result from StemDJ (parts 5–11 of 15) is used there from the start.
 *  3. 10 s of audio with those parts on the NPU, and on the CPU only.
 * The plan is saved only if it is really faster than the CPU.
 */
class NpuTester(private val app: Context, private val scope: CoroutineScope) {
    companion object {
        /** The NPU path needs a Qualcomm Snapdragon (Hexagon) and an arm64 build (as in StemDJ). */
        fun supported(): Boolean =
            Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
                ((Build.VERSION.SDK_INT >= 31 && Build.SOC_MANUFACTURER.equals("QTI", ignoreCase = true)) ||
                    Build.HARDWARE.startsWith("qcom", ignoreCase = true))
    }

    private val _state = MutableStateFlow(NpuTestState())
    val state: StateFlow<NpuTestState> = _state

    fun run(fullScan: Boolean = false) {
        if (_state.value.running) return
        _state.value = NpuTestState(running = true, step = "準備模型…")
        scope.launch {
            val lines = mutableListOf<String>()
            fun line(s: String) {
                lines += s
                _state.update { it.copy(lines = lines.toList()) }
            }
            suspend fun probe(title: String, cfg: String, timeoutMs: Long): String {
                _state.update { it.copy(step = title) }
                val live = launch {
                    while (isActive) {
                        delay(2000)
                        val detail = withContext(Dispatchers.IO) { NpuProber.currentStep(app) }
                        if (detail != null) _state.update { it.copy(step = "$title\n$detail") }
                    }
                }
                try {
                    return NpuProber.probe(app, cfg, timeoutMs)
                } finally {
                    live.cancel()
                }
            }

            var ok = false
            try {
                val manifest = withContext(Dispatchers.IO) {
                    Songs.ensureAsset(app, NPU_TINY_ASSET)
                    Songs.ensureModel(app)
                }
                val nParts = withContext(Dispatchers.IO) { manifest.readLines().count { it.startsWith("part ") } }

                val tiny = probe("檢查 NPU 能不能用", NPU_TINY, 3 * 60_000L)
                if (!tiny.startsWith("RESULT npu=1")) {
                    line("這支手機的 NPU 不能用：${summary(tiny)}")
                } else {
                    line("NPU 可以用")
                    val base = NPU_CONFIGS[0]
                    if (Settings.npuParts(app) == null && Build.MODEL == "SM-F9710" && nParts == 15) {
                        Settings.setNpuParts(app, "15:4,5,6,7,8,9,10")  // StemDJ's result on this phone
                    }
                    val saved = Settings.npuParts(app)?.split(":")
                    val okParts = mutableListOf<Int>()
                    if (!fullScan && saved != null && saved.size == 2 && saved[0].toIntOrNull() == nParts) {
                        val known = saved[1].split(",").mapNotNull { it.toIntOrNull() }
                        for (i in known) {
                            val r = probe("編譯第 ${i + 1} 塊（共 ${known.size} 塊要編譯）", "$base;stemdj_only_part=$i", 10 * 60_000L)
                            if (r.startsWith("RESULT npu=1")) okParts += i
                        }
                    } else {
                        for (i in 0 until nParts) {
                            val r = probe("逐塊測試：第 ${i + 1}/$nParts 塊", "$base;stemdj_only_part=$i", 10 * 60_000L)
                            if (r.startsWith("RESULT npu=1")) okParts += i
                        }
                        Settings.setNpuParts(app, "$nParts:${okParts.joinToString(",")}")
                    }
                    line("模型 $nParts 塊裡有 ${okParts.size} 塊可以用 NPU")
                    if (okParts.isNotEmpty()) {
                        val hybrid = probe("NPU＋CPU 分 10 秒音訊", "$base;stemdj_npu_parts=${okParts.joinToString(",")}", 15 * 60_000L)
                        val cpu = probe("只用 CPU 分 10 秒音訊（對照）", "$base;stemdj_npu_parts=-1", 10 * 60_000L)
                        val tNpu = infer(hybrid)
                        val tCpu = infer(cpu)
                        if (hybrid.startsWith("RESULT npu=1") && tNpu != null && tCpu != null) {
                            val fell = Regex("fell back to CPU:([ 0-9]+)").find(hybrid)?.groupValues?.get(1)
                                ?.trim()?.split(" ")?.mapNotNull { it.toIntOrNull() }.orEmpty()
                            val parts = okParts - fell.toSet()
                            val msg = "10 秒音訊：NPU %.1f 秒，CPU %.1f 秒".format(tNpu, tCpu)
                            if (parts.isNotEmpty() && tNpu < tCpu * 0.9f) {
                                Settings.setNpuConfig(app, "$base;stemdj_npu_parts=${parts.joinToString(",")}")
                                Settings.setUseNpu(app, true)
                                Settings.setNpuSummary(app, "$msg（快 %.1f 倍）".format(tCpu / tNpu))
                                line("$msg，之後用 NPU 分離")
                                ok = true
                            } else {
                                Settings.setNpuConfig(app, null)
                                Settings.setNpuSummary(app, "$msg：NPU 沒有比較快，用 CPU")
                                line("$msg：NPU 沒有比較快，維持 CPU")
                            }
                        } else {
                            line("NPU＋CPU：${summary(hybrid)}；CPU：${summary(cpu)}")
                        }
                    }
                }
            } catch (e: Exception) {
                line("錯誤：${e.message ?: e.javaClass.simpleName}")
            }
            _state.update { it.copy(running = false, step = "", ok = ok) }
        }
    }

    private fun infer(r: String): Float? = Regex("infer=([0-9.]+)").find(r.lineSequence().first())?.groupValues?.get(1)?.toFloatOrNull()

    private fun summary(r: String): String {
        val first = r.lineSequence().firstOrNull().orEmpty()
        return when {
            first.startsWith("RESULT npu=1") -> "可用"
            first.startsWith("RESULT npu=0") -> "退回 CPU"
            first.startsWith("RESULT crash") -> "NPU 程序當掉"
            else -> first.removePrefix("RESULT ").take(120)
        }
    }
}
