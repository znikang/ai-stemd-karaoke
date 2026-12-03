package com.znikang.karaoke

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.LinkedBlockingDeque
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed interface SepState {
    data class Running(val stage: String, val progress: Float, val npu: Boolean = false) : SepState
    /** [detail]: where the time went (Mac: upload / separation / download, sizes and speeds). */
    data class Done(val seconds: Float, val npu: Boolean = false, val detail: String = "") : SepState
    data class Failed(val message: String) : SepState
}

/**
 * Separation progress per song key, in the main process. The service runs in
 * its own process (":separation") and sends every change as a broadcast;
 * [listen] (from App, main process only) turns them back into states.
 */
object SeparationStatus {
    private val _states = MutableStateFlow<Map<String, SepState>>(emptyMap())
    val states: StateFlow<Map<String, SepState>> = _states
    private val updated = ConcurrentHashMap<String, Long>()
    val titles = ConcurrentHashMap<String, String>()

    fun set(key: String, s: SepState) {
        updated[key] = SystemClock.elapsedRealtime()
        _states.update { it + (key to s) }
    }

    fun lastUpdate(key: String): Long = updated[key] ?: 0L

    /** Lyrics work per song: a status line while it runs, LYRICS_DONE when lyrics.json was written. */
    private val _lyrics = MutableStateFlow<Map<String, String>>(emptyMap())
    val lyrics: StateFlow<Map<String, String>> = _lyrics
    const val LYRICS_DONE = "done"
    private val lyricsUpdated = ConcurrentHashMap<String, Long>()
    fun lyricsUpdate(key: String): Long = lyricsUpdated[key] ?: 0L
    fun setLyrics(key: String, msg: String) {
        lyricsUpdated[key] = SystemClock.elapsedRealtime()
        _lyrics.update { it + (key to msg) }
    }

    fun sendLyrics(context: Context, key: String, msg: String) {
        Log.i("Karaoke", "lyrics status $key: $msg")
        context.sendBroadcast(Intent(ACTION).setPackage(context.packageName).putExtra("key", key)
            .putExtra("type", "lyrics").putExtra("message", msg))
    }

    const val ACTION = "com.znikang.karaoke.SEPARATION_STATUS"

    /** Service side: publish [s] for [key] to the main process. */
    fun send(context: Context, key: String, s: SepState) {
        val i = Intent(ACTION).setPackage(context.packageName).putExtra("key", key)
        when (s) {
            is SepState.Running -> i.putExtra("type", "running").putExtra("stage", s.stage)
                .putExtra("progress", s.progress).putExtra("npu", s.npu)
            is SepState.Done -> i.putExtra("type", "done").putExtra("seconds", s.seconds).putExtra("npu", s.npu)
            is SepState.Failed -> i.putExtra("type", "failed").putExtra("message", s.message)
        }
        context.sendBroadcast(i)
    }

    /** Main process: receive the service's broadcasts. */
    fun listen(context: Context) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val key = i.getStringExtra("key") ?: return
                if (i.getStringExtra("type") == "lyrics") return setLyrics(key, i.getStringExtra("message") ?: "")
                val s = when (i.getStringExtra("type")) {
                    "running" -> SepState.Running(i.getStringExtra("stage") ?: "", i.getFloatExtra("progress", 0f), i.getBooleanExtra("npu", false))
                    "done" -> SepState.Done(i.getFloatExtra("seconds", 0f), i.getBooleanExtra("npu", false))
                    else -> SepState.Failed(i.getStringExtra("message") ?: "")
                }
                set(key, s)
            }
        }
        ContextCompat.registerReceiver(context, r, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
}

/**
 * Splits a song into 伴奏 + 人聲 on the phone, as a foreground service so it
 * keeps going with the screen off or another app in front. One at a time.
 * Runs in its own process (":separation"): if the NPU driver aborts it, or it
 * runs out of memory, the song that is playing keeps playing.
 */
class SeparationService : Service() {

    /**
     * [npuConfig] "" = CPU (passed in by the main process, which owns the settings).
     * [lyricsOnly]: the song is separated already, only make its lyrics.
     */
    private data class Job(
        val key: String, val title: String, val npuConfig: String, val lyricsOnly: Boolean = false,
        val model: LyricsModel = LyricsModel.SENSEVOICE,  // 設定 → 歌詞辨識模型
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** Waiting jobs; the song being sung goes to the front ([EXTRA_FIRST]). */
    private val queue = LinkedBlockingDeque<Job>()
    private val cancelRequested = AtomicBoolean(false)
    private val queued = ConcurrentHashMap.newKeySet<String>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var current: String? = null
    @Volatile private var inWhisper = false
    @Volatile private var currentTitle = ""
    @Volatile private var currentLyrics = false
    @Volatile private var lastStartId = 0
    private val pending = AtomicInteger(0)
    private var lastPct = -1
    private var lastStage = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, "分離人聲", NotificationManager.IMPORTANCE_LOW))
        scope.launch {
            while (isActive) {
                val job = runInterruptible { queue.take() }
                queued.remove(job.key)
                if (cancelled.remove(job.key)) { finishOne(); continue }
                run(job)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_HIDDEN || intent?.action == ACTION_SHOWN) {
            setVisible(intent.action == ACTION_SHOWN)
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.hasExtra(EXTRA_VISIBLE) == true) visible = intent.getBooleanExtra(EXTRA_VISIBLE, true)
        if (intent?.action == ACTION_CANCEL) {
            val key = intent.getStringExtra(EXTRA_KEY)
            if (key != null && key != current && key in queued) {
                cancelled.add(key)
                if (queue.firstOrNull { it.key == key }?.lyricsOnly == true) {
                    Songs.whisperTriedMark(this, key).writeText("stopped")  // not again by itself
                    SeparationStatus.sendLyrics(this, key, LYRICS_STOPPED)
                } else {
                    SeparationStatus.send(this, key, SepState.Failed("已取消"))
                }
            } else if ((key == null || key == current) && inWhisper) {
                stopWhisper(current ?: key ?: "")
            } else if (key == null || key == current) {
                cancelRequested.set(true)
                NativeBridge.cancelSeparation(App.instance.native)
            }
            // Any other key: not here (finished, or never arrived): nothing to stop, and
            // the song being separated now must not be stopped by mistake.
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        val key = intent?.getStringExtra(EXTRA_KEY)
        if (!goForeground(notification("準備中…", 0f))) {
            key?.let { SeparationStatus.send(this, it, SepState.Failed("系統不允許背景分離")) }
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        val first = intent?.getBooleanExtra(EXTRA_FIRST, false) == true
        if (key != null && key in queued && first) {
            // Already waiting: the song being sung moves to the front.
            queue.firstOrNull { it.key == key }?.let { j -> if (queue.remove(j)) queue.addFirst(j) }
        }
        if (key == null || key in queued || key == current) {
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        pending.incrementAndGet()
        cancelled.remove(key)
        queued.add(key)
        val lyricsOnly = intent.getBooleanExtra(EXTRA_LYRICS_ONLY, false)
        val job = Job(key, intent.getStringExtra(EXTRA_TITLE) ?: "", intent.getStringExtra(EXTRA_NPU) ?: "", lyricsOnly,
            LyricsModel.of(intent.getStringExtra(EXTRA_MODEL)))
        place(job, first)
        Log.i("Karaoke", "queued ${if (lyricsOnly) "lyrics" else "separation"} $key first=$first; running=$current; waiting=${queue.map { it.key }}")
        announceWaiting()
        return START_NOT_STICKY
    }

    /**
     * Separations go before other lyrics work: a song to sing must not wait behind
     * 重新對時間 of others. [first]: the song being sung goes next, lyrics too: with
     * SenseVoice its timing takes well under a minute, while each separation waiting
     * takes minutes (behind all of them it looked stuck at 等對歌詞時間).
     */
    private fun place(job: Job, first: Boolean) = synchronized(queue) {
        val l = ArrayList(queue)
        val seps = l.count { !it.lyricsOnly }
        val at = when {
            first -> 0                       // the song being sung: right after what runs now
            !job.lyricsOnly -> seps          // after the separations, before any lyrics work
            else -> l.size
        }
        l.add(at, job)
        queue.clear()
        queue.addAll(l)
    }

    /** "排隊中｜<what is running now>" (the 曲庫 shows 等分離（前面：…）). */
    private fun waitingStage(): String {
        val c = current ?: return "排隊中"
        val what = if (currentLyrics) "對歌詞時間" else "分離"
        return "排隊中｜$what「${currentTitle.ifEmpty { c }}」"
    }

    /** Waiting work: what it waits for now (lyrics: also how many are ahead). */
    private fun announceWaiting() {
        val ahead = ArrayList(queue)
        for ((i, j) in ahead.withIndex()) {
            if (!j.lyricsOnly) {
                SeparationStatus.send(this, j.key, SepState.Running(waitingStage(), 0f))
            } else {
                val now = current?.let { c -> (if (currentLyrics) "對歌詞時間" else "分離") + "「${currentTitle.ifEmpty { c }}」" }
                val more = if (i > 0) "，再 $i 首" else ""
                SeparationStatus.sendLyrics(this, j.key, LYRICS_WAITING_PREFIX + (now?.let { "（前面：$it$more）" } ?: ""))
            }
        }
    }

    /**
     * The app came on / left the screen. Leaving: a running Whisper is stopped and
     * waiting lyrics work is set aside (LYRICS_PAUSED); the main process queues it
     * again when the app is back. Separations go on.
     */
    private fun setVisible(on: Boolean) {
        visible = on
        Log.i("Karaoke", "app ${if (on) "shown" else "hidden"}; running=$current whisper=$inWhisper")
        handler.removeCallbacks(stopAway)
        if (on) return
        // A short look at another app must not restart the work (SenseVoice needs ~half a
        // minute a song): what is running gets STOP_AWAY_MS more, then it is stopped.
        if (inWhisper) handler.postDelayed(stopAway, STOP_AWAY_MS)
        val dropped = synchronized(queue) { queue.filter { it.lyricsOnly }.also { queue.removeAll(it.toSet()) } }
        for (j in dropped) {
            queued.remove(j.key)
            SeparationStatus.sendLyrics(this, j.key, LYRICS_PAUSED)
            finishOne()
        }
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var awayCancelled = false
    private fun cancelledAway() = awayCancelled.also { awayCancelled = false }

    /**
     * Still away STOP_AWAY_MS after leaving, still listening: stop it. The cancel does not
     * reliably stop whisper.cpp mid-pass (the reports showed it running on for minutes), so
     * with no separation left to do here this process ends: that stops it at once. The
     * song's timing starts again when the app is back; WAVs a separation left uncompressed
     * are compressed by the app at its next start.
     */
    private val stopAway = Runnable {
        if (visible || !inWhisper) return@Runnable
        awayCancelled = true
        NativeBridge.whisperCancel()
        NativeBridge.senseVoiceCancel()
        if (queue.none { !it.lyricsOnly }) {
            current?.let { SeparationStatus.sendLyrics(this, it, LYRICS_PAUSED) }
            Log.i("Karaoke", "away ${STOP_AWAY_MS / 1000} s during Whisper: ending the separation process")
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    /**
     * 停止 on a song Whisper is timing: whisper.cpp can't be stopped reliably mid-pass,
     * so this process ends (the app queues the songs that were waiting here again).
     * Not run again by itself; 重新對時間 does it.
     */
    private fun stopWhisper(key: String) {
        if (key.isNotEmpty()) {
            Songs.whisperTriedMark(this, key).writeText("stopped")
            SeparationStatus.sendLyrics(this, key, LYRICS_STOPPED)
        }
        NativeBridge.whisperCancel()
        Log.i("Karaoke", "停止 during Whisper ($key): ending the separation process; waiting=${queue.map { it.key }}")
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun run(job: Job) {
        val app = App.instance
        cancelRequested.set(false)
        current = job.key
        currentTitle = job.title
        currentLyrics = job.lyricsOnly
        Log.i("Karaoke", "start ${if (job.lyricsOnly) "lyrics" else "separation"} ${job.key}; waiting=${queue.map { it.key }}")
        announceWaiting()
        lastPct = -1
        lastStage = ""
        val wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Karaoke:separation")
        wakeLock.acquire(60 * 60 * 1000L)
        val t0 = SystemClock.elapsedRealtime()

        var npu = false
        fun report(stage: String, p: Float) {
            val pct = (p * 100).toInt()
            if (pct == lastPct && stage == lastStage) return
            lastPct = pct
            lastStage = stage
            SeparationStatus.send(this, job.key, SepState.Running(stage, p, npu))
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification("${job.title}：$stage $pct%", p))
        }

        if (job.lyricsOnly) {
            try {
                makeLyrics(job)
            } finally {
                current = null
                if (wakeLock.isHeld) wakeLock.release()
                finishOne()
            }
            return
        }
        var separated = false
        var vocals: Pcm? = null
        try {
            report(if (job.npuConfig.isEmpty()) "載入模型" else "載入模型（NPU）", 0f)
            val model = Songs.ensureModel(this)
            NativeBridge.loadModel(app.native, model.path, job.npuConfig)?.let { error(it) }
            npu = NativeBridge.npuActive(app.native)
            if (cancelRequested.get()) throw InterruptedException()
            report("解碼原曲", 0f)
            // All in memory: the original decoded, separated, the two parts encoded to AAC.
            // No WAV is written (a 4-minute song used to leave ~160 MB of them on the way).
            val original = Songs.pcm(this, job.key, Songs.Part.ORIGINAL) ?: error("找不到原曲檔")
            val stage = if (npu) "分離人聲 · NPU" else "分離人聲"
            val parts = try {
                NativeBridge.separatePcm(app.native, original.handle, Songs.dir(this, job.key).path, ProgressListener { p ->
                    report(stage, p)
                })
            } finally {
                original.close()
            }
            if (parts == null) {
                val err = NativeBridge.lastError(app.native) ?: "分離失敗"
                SeparationStatus.send(this, job.key, SepState.Failed(if (err == "cancelled") "已取消" else err))
            } else {
                val inst = Pcm(parts[0])
                vocals = Pcm(parts[1])
                try {
                    report("存成伴奏和人聲", 1f)
                    AacFile.encodePcm(inst, File(Songs.dir(this, job.key), "instrumental.m4a"), Songs.BITRATE)
                    AacFile.encodePcm(vocals, File(Songs.dir(this, job.key), "vocals.m4a"), Songs.BITRATE)
                } finally {
                    inst.close()
                }
                // Older WAVs of the song (an earlier run), and the caches of other vocals.
                for (f in listOf(Songs.instrumental(this, job.key), Songs.vocals(this, job.key))) f.delete()
                File(Songs.dir(this, job.key), "vocal.pitch").delete()
                File(Songs.dir(this, job.key), "vocal.act").delete()
                SeparationStatus.send(this, job.key, SepState.Done((SystemClock.elapsedRealtime() - t0) / 1000f, npu))
                separated = true
            }
        } catch (e: InterruptedException) {
            SeparationStatus.send(this, job.key, SepState.Failed("已取消"))
        } catch (e: Throwable) {
            SeparationStatus.send(this, job.key, SepState.Failed(e.message ?: e.javaClass.simpleName))
        }
        try {
            // 伴唱 is usable already; from the vocals still in memory: where the singing is
            // (for 間奏), the original's pitch (音準評分), then the lyrics.
            if (separated) {
                runCatching { VocalActivity.load(this, job.key, vocals) }
                runCatching { RefPitch.load(this, job.key, vocals) }
            }
            if (separated && !cancelRequested.get()) makeLyrics(job, vocals)
        } finally {
            vocals?.close()
            // An older version's original.wav (if any) -> AAC; nothing to do otherwise.
            if (separated) runCatching { Songs.compress(this, job.key) }.onFailure { Log.w("Karaoke", "compress", it) }
            current = null
            if (wakeLock.isHeld) wakeLock.release()
            finishOne()
        }
    }

    /**
     * lyrics.json for the song, as StemDJ makes it on the phone: LRCLIB by the
     * song's tags, Whisper on the vocals, the lyrics aligned word by word.
     * Lyrics that already have word timing are kept.
     */
    private fun makeLyrics(job: Job, vocalsPcm: Pcm? = null) {
        val store = LyricsStore(this)
        val have = store.load(job.key)
        if (have?.hasWords == true) {
            SeparationStatus.sendLyrics(this, job.key, SeparationStatus.LYRICS_DONE)
            return
        }
        // Whisper keeps the CPU busy for minutes: only while the app is on screen.
        if (!visible) {
            SeparationStatus.sendLyrics(this, job.key, LYRICS_PAUSED)
            return
        }
        // A stop from here on (even while the model loads) is kept until the next job.
        NativeBridge.whisperResetCancel()
        inWhisper = true
        if (!visible) {  // left the screen just now
            inWhisper = false
            SeparationStatus.sendLyrics(this, job.key, LYRICS_PAUSED)
            return
        }
        val phone = PhoneLyrics(this, asr = job.model.asr(this))
        try {
            // The vocals as a small 16 kHz mono WAV (what the recognizers read): from the vocals
            // just separated (in memory), or the kept ones decoded for this.
            SeparationStatus.sendLyrics(this, job.key, "準備人聲（解開音訊）…")
            val vocals = Songs.lyricsWav(this, job.key, vocalsPcm) ?: error("找不到人聲")
            val tags = store.loadTags(job.key) ?: SongTags(job.title, "", "", 0.0)
            val l = try {
                phone.make(vocals.file, have, tags) { msg ->
                    SeparationStatus.sendLyrics(this, job.key, msg)
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification("${job.title}：$msg", 1f))
                }
            } finally {
                vocals.done()
            }
            Songs.whisperTriedMark(this, job.key).writeText("")
            // Which model, how long it listened, how much it matched: to compare them (歌詞 → 目前).
            val how = "${job.model.label}，聽 ${phone.lastListenSeconds.toInt()} 秒，對上 ${(phone.lastMatched * 100).toInt()}%"
            Log.i("Karaoke", "lyrics ${job.key}: $how; ${if (l != null) "saved" else "none"}")
            if (l != null) {
                store.save(job.key, if (l.source.startsWith("手機")) l.copy(source = "${l.source} · $how") else l)
                SeparationStatus.sendLyrics(this, job.key, SeparationStatus.LYRICS_DONE)
            } else {
                // Nothing found or heard (an instrumental): remember it, don't redo it every time.
                if (have == null) Songs.noLyricsMark(this, job.key).writeText("")
                SeparationStatus.sendLyrics(this, job.key, if (have != null) SeparationStatus.LYRICS_DONE else NO_LYRICS)
            }
        } catch (e: Exception) {
            SeparationStatus.sendLyrics(this, job.key,
                if (!visible && cancelledAway()) LYRICS_PAUSED else "歌詞失敗：${e.message ?: e.javaClass.simpleName}")
        } finally {
            inWhisper = false
            phone.release()
        }
    }

    private fun finishOne() {
        if (pending.decrementAndGet() <= 0) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(lastStartId)
        }
    }

    // Android 15+: processing services get a time budget.
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelRequested.set(true)
        NativeBridge.cancelSeparation(App.instance.native)
        stopSelf()
    }

    override fun onDestroy() {
        cancelRequested.set(true)
        NativeBridge.cancelSeparation(App.instance.native)
        scope.cancel()
        super.onDestroy()
    }

    /** dataSync first: StemDJ found mediaProcessing refused on the Galaxy Z Fold 8. */
    private fun goForeground(n: Notification): Boolean {
        val types = when {
            Build.VERSION.SDK_INT >= 35 -> listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
            )
            Build.VERSION.SDK_INT >= 29 -> listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> listOf(0)
        }
        for (type in types) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, n, type)
                return true
            } catch (e: RuntimeException) {
                Log.w("Karaoke", "startForeground(type=$type) refused", e)
            }
        }
        return false
    }

    private fun notification(text: String, progress: Float): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, SeparationService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("卡拉OK：分離人聲")
            .setContentText(text)
            .setProgress(100, (progress * 100).toInt(), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "停止", cancel)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "separation"
        private const val NOTIFICATION_ID = 7
        private const val ACTION_CANCEL = "com.znikang.karaoke.CANCEL"
        private const val EXTRA_KEY = "key"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_NPU = "npu"
        private const val EXTRA_LYRICS_ONLY = "lyricsOnly"
        private const val EXTRA_FIRST = "first"
        private const val EXTRA_MODEL = "lyricsModel"
        const val NO_LYRICS = "網站找不到這首的歌詞（新歌常常還沒有）：到「歌詞」貼上歌詞，會自動對時間"
        const val LYRICS_WAITING = "排隊抓歌詞（正在分離的那首做完就輪到）"
        /** Queued lyrics work, with what is ahead: "等對歌詞時間（前面：分離「…」，再 2 首）". */
        const val LYRICS_WAITING_PREFIX = "等對歌詞時間"

        fun lyricsWaiting(msg: String) = msg == LYRICS_WAITING || msg.startsWith(LYRICS_WAITING_PREFIX)
        const val LYRICS_BROKEN = "歌詞中斷（可在曲庫 ⋯ 重新抓歌詞）"
        /** Whisper waits for the app to be on screen again (it is not run in the background). */
        const val LYRICS_PAUSED = "回到 App 時再對歌詞時間"
        /** How long lyrics work goes on after the app leaves the screen. */
        private const val STOP_AWAY_MS = 120_000L
        const val LYRICS_STOPPED = "已停止對歌詞時間（可在曲庫 ⋯ 重新對時間）"
        private const val ACTION_HIDDEN = "hidden"
        private const val ACTION_SHOWN = "shown"
        private const val EXTRA_VISIBLE = "visible"

        /** Separation process: whether the app is on screen (Whisper runs only then). */
        @Volatile private var visible = true

        /**
         * Main process, from the screen's onStart / onStop. Leaving: the separation
         * process stops Whisper (only told when there is work there). Back: lyrics
         * work set aside goes back in the queue.
         */
        fun appVisible(context: Context, on: Boolean) {
            val lyricsBusy = SeparationStatus.lyrics.value.any { (_, v) -> !lyricsFinished(v) }
            val separating = SeparationStatus.states.value.any { (k, v) -> v is SepState.Running && k !in MacSeparation.active }
            if (lyricsBusy || separating) runCatching {
                context.startService(Intent(context, SeparationService::class.java).setAction(if (on) ACTION_SHOWN else ACTION_HIDDEN))
            }
            if (on) for ((k, v) in SeparationStatus.lyrics.value) {
                if (v == LYRICS_PAUSED) enqueueLyrics(context, k, SeparationStatus.titles[k] ?: k)
            }
        }

        /** A lyrics status that is not going to change by itself. */
        fun lyricsFinished(msg: String) =
            msg == SeparationStatus.LYRICS_DONE || msg == NO_LYRICS || msg == LYRICS_BROKEN || msg == LYRICS_PAUSED || msg == LYRICS_STOPPED || msg.startsWith("歌詞失敗")

        /** Main process: make the lyrics of a song that is separated already (or re-time them). */
        fun enqueueLyrics(context: Context, key: String, title: String, first: Boolean = true) {
            // Who asked (karaoke-log.txt): the caller's method names.
            val by = Throwable().stackTrace.drop(1).take(3).joinToString(" < ") { it.methodName.substringBefore('$') }
            Log.i("Karaoke", "enqueue lyrics $key by $by")
            SeparationStatus.setLyrics(key, LYRICS_WAITING)
            ContextCompat.startForegroundService(
                context,
                Intent(context, SeparationService::class.java).putExtra(EXTRA_KEY, key).putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_LYRICS_ONLY, true).putExtra(EXTRA_FIRST, first).putExtra(EXTRA_VISIBLE, App.visible)
                    .putExtra(EXTRA_MODEL, Settings.lyricsModel(context)),
            )
        }

        /**
         * Main process: queue [key]; it is separated with the current NPU/CPU setting.
         * [first]: the song being sung, ahead of the others (after the one running now).
         */
        fun enqueue(context: Context, key: String, title: String, first: Boolean = false) {
            SeparationStatus.titles[key] = title
            SeparationStatus.set(key, SepState.Running("排隊中", 0f))
            ContextCompat.startForegroundService(
                context,
                Intent(context, SeparationService::class.java).putExtra(EXTRA_KEY, key).putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_NPU, Settings.separationConfig(context)).putExtra(EXTRA_FIRST, first)
                    .putExtra(EXTRA_VISIBLE, App.visible).putExtra(EXTRA_MODEL, Settings.lyricsModel(context)),
            )
        }

        /** Stops [key]: dropped from the queue if waiting, cancelled if running. */
        fun cancel(context: Context, key: String) {
            context.startService(Intent(context, SeparationService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_KEY, key))
        }
    }
}
