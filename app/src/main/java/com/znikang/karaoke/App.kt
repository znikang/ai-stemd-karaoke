package com.znikang.karaoke

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * One native engine per process. Main process: playback (the screen). The
 * ":separation" and ":npuprobe" processes use their own copy for the model.
 */
class App : Application() {
    val native: Long by lazy { NativeBridge.create() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        instance = this
        Diagnostics.install(this)
        Thread { LyricsModel.removeDropped(this) }.start()
        val qnnCache = File(filesDir, "qnn").apply { mkdirs() }
        NativeBridge.setPaths(native, qnnCache.path, applicationInfo.nativeLibraryDir)
        if (isMainProcess()) {
            Diagnostics.writeReport(this)  // Download/karaoke-log.txt: how the last runs ended
            SeparationStatus.listen(this)
            scope.launch { watchSeparation() }
        }
    }

    /**
     * The separation process can die without saying so (the NPU driver aborts
     * it, or the system kills it for memory). A song still "running" with no
     * such process left is marked failed; if it ran on the NPU, the NPU is
     * switched off and the song is separated again on the CPU.
     */
    private suspend fun watchSeparation() {
        while (true) {
            delay(5_000)
            // (Songs going through the Mac run in this process, not in :separation.)
            val running = SeparationStatus.states.value.filterValues { it is SepState.Running }.filterKeys { it !in MacSeparation.active }
            val lyricsBusy = SeparationStatus.lyrics.value.filterValues { !SeparationService.lyricsFinished(it) }
            if ((running.isEmpty() && lyricsBusy.isEmpty()) || separationProcessAlive()) continue
            // Lyrics work that died with the process (or never got there).
            for (key in lyricsBusy.keys) {
                if (SystemClock.elapsedRealtime() - SeparationStatus.lyricsUpdate(key) < 15_000) continue
                SeparationStatus.setLyrics(key, SeparationService.LYRICS_BROKEN)
            }
            for ((key, st) in running) {
                if (SystemClock.elapsedRealtime() - SeparationStatus.lastUpdate(key) < 10_000) continue
                val usedNpu = (st as SepState.Running).npu || Settings.separationConfig(this).isNotEmpty()
                if (usedNpu) {
                    Settings.setUseNpu(this, false)
                    SeparationService.enqueue(this, key, SeparationStatus.titles[key] ?: key)
                    SeparationStatus.set(key, SepState.Running("NPU 中斷，改用 CPU 重新分離", 0f))
                } else {
                    SeparationStatus.set(key, SepState.Failed("分離中斷（可能記憶體不足）"))
                }
            }
        }
    }

    private fun separationProcessAlive(): Boolean {
        val am = getSystemService(ActivityManager::class.java)
        return am.runningAppProcesses?.any { it.processName.endsWith(":separation") } == true
    }

    private fun isMainProcess(): Boolean =
        Build.VERSION.SDK_INT < 28 || Application.getProcessName() == packageName

    companion object {
        lateinit var instance: App
            private set
        /** The app is on screen (MainActivity between onStart and onStop): background work slows down when not. */
        @Volatile var visible = false
    }
}
