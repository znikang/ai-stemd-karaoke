package com.znikang.karaoke

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ContentUris
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * When something goes wrong on a phone with no computer at hand: every start
 * writes Download/karaoke-log.txt (open it from 檔案 / Files and send it) with
 * how the app's last processes ended (crash, killed for memory, ANR, …), the
 * last Java crash's stack, and this app's recent log lines.
 */
object Diagnostics {
    private const val NAME = "karaoke-log.txt"
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    /** First thing in Application.onCreate: keeps the stack of an uncaught exception for the next report. */
    fun install(app: Application) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val proc = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else ""
                File(app.filesDir, "last_crash.txt").writeText("${fmt.format(Date())} $proc [${t.name}]\n" + Log.getStackTraceString(e))
            }
            prev?.uncaughtException(t, e)
        }
    }

    /** Writes the report in the background (main process, each start; 設定 → 診斷報告). [done]: on that thread. */
    fun writeReport(app: Application, done: ((Boolean) -> Unit)? = null) {
        if (Build.VERSION.SDK_INT < 29) { done?.invoke(false); return }
        Thread({
            val ok = runCatching { save(app, report(app)) }.onFailure { Log.w("Karaoke", "diagnostics", it) }.isSuccess
            done?.invoke(ok)
        }, "Diagnostics").start()
    }

    /**
     * CPU used by each of the app's processes and their busiest threads since they
     * started (from /proc): what keeps working in the background.
     */
    private fun cpu(app: Application): String {
        val sb = StringBuilder("== CPU（程序啟動以來）==\n")
        val hz = 100.0  // USER_HZ on Android
        val uptime = runCatching { File("/proc/uptime").readText().split(" ")[0].toDouble() }.getOrDefault(0.0)
        val am = app.getSystemService(ActivityManager::class.java)
        for (p in am.runningAppProcesses.orEmpty().filter { it.uid == android.os.Process.myUid() }) {
            val st = runCatching { File("/proc/${p.pid}/stat").readText() }.getOrNull() ?: continue
            val f = st.substringAfterLast(") ").split(" ")
            val cpu = (f[11].toLong() + f[12].toLong()) / hz          // utime + stime
            val age = uptime - f[19].toLong() / hz                     // since starttime
            sb.append("${p.processName} pid=${p.pid} 用了 ${"%.1f".format(cpu)} 秒 CPU／活了 ${"%.0f".format(age)} 秒 importance=${p.importance}\n")
            val threads = File("/proc/${p.pid}/task").listFiles().orEmpty().mapNotNull { t ->
                runCatching {
                    val s = File(t, "stat").readText()
                    val name = s.substringAfter('(').substringBeforeLast(')')
                    val g = s.substringAfterLast(") ").split(" ")
                    name to (g[11].toLong() + g[12].toLong()) / hz
                }.getOrNull()
            }.sortedByDescending { it.second }
            for ((name, s) in threads.take(15)) sb.append("    ${"%7.1f".format(s)} 秒  $name\n")
        }
        return sb.append('\n').toString()
    }

    private fun report(app: Application): String {
        val sb = StringBuilder()
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
        sb.append("Karaoke $version · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}\n")
        sb.append("寫入：${fmt.format(Date())}\n\n")
        runCatching { sb.append(cpu(app)) }
        File(app.filesDir, "last_crash.txt").takeIf { it.isFile }?.let {
            sb.append("== 上次閃退（Java）==\n").append(it.readText().take(8000)).append("\n\n")
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val am = app.getSystemService(ActivityManager::class.java)
            sb.append("== 最近結束的程序 ==\n")
            for (r in am.getHistoricalProcessExitReasons(app.packageName, 0, 20)) {
                sb.append("${fmt.format(Date(r.timestamp))} ${r.processName} pid=${r.pid} ${reason(r.reason)} status=${r.status} ")
                    .append("importance=${r.importance} pss=${r.pss / 1024}MB rss=${r.rss / 1024}MB ${r.description.orEmpty()}\n")
                if (r.reason == ApplicationExitInfo.REASON_ANR) runCatching {
                    r.traceInputStream?.bufferedReader()?.useLines { ls -> ls.take(120).forEach { sb.append("    ").append(it).append('\n') } }
                }
            }
            sb.append('\n')
        }
        // This app's own log lines (all its processes, earlier runs included while the buffer holds them).
        runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-b", "main,system,crash", "-t", "1500", "-v", "time"))
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            sb.append("== logcat ==\n").append(text.takeLast(300_000))
        }
        return sb.toString()
    }

    private fun reason(r: Int) = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "reason $r"
    }

    /** Download/karaoke-log.txt, overwritten each time (MediaStore: no permission needed). */
    private fun save(app: Application, text: String) {
        val cr = app.contentResolver
        val coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val existing = cr.query(coll, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(NAME), null)
            ?.use { c -> if (c.moveToFirst()) ContentUris.withAppendedId(coll, c.getLong(0)) else null }
        val uri = existing ?: cr.insert(coll, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }) ?: return
        cr.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) }
    }
}
