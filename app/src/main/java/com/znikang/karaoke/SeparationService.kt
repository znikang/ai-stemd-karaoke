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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed interface SepState {
    data class Running(val stage: String, val progress: Float, val npu: Boolean = false) : SepState
    data class Done(val seconds: Float, val npu: Boolean = false) : SepState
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

    /** [npuConfig] "" = CPU (passed in by the main process, which owns the settings). */
    private data class Job(val key: String, val title: String, val npuConfig: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<Job>(Channel.UNLIMITED)
    private val cancelRequested = AtomicBoolean(false)
    private val queued = ConcurrentHashMap.newKeySet<String>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var current: String? = null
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
            for (job in queue) {
                queued.remove(job.key)
                if (cancelled.remove(job.key)) { finishOne(); continue }
                run(job)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            val key = intent.getStringExtra(EXTRA_KEY)
            if (key != null && key != current && key in queued) {
                cancelled.add(key)
                SeparationStatus.send(this, key, SepState.Failed("已取消"))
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
        if (key == null || key in queued || key == current) {
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        pending.incrementAndGet()
        cancelled.remove(key)
        queued.add(key)
        SeparationStatus.send(this, key, SepState.Running("排隊中", 0f))
        queue.trySend(Job(key, intent.getStringExtra(EXTRA_TITLE) ?: "", intent.getStringExtra(EXTRA_NPU) ?: ""))
        return START_NOT_STICKY
    }

    private fun run(job: Job) {
        val app = App.instance
        cancelRequested.set(false)
        current = job.key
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

        try {
            report(if (job.npuConfig.isEmpty()) "載入模型" else "載入模型（NPU）", 0f)
            val model = Songs.ensureModel(this)
            NativeBridge.loadModel(app.native, model.path, job.npuConfig)?.let { error(it) }
            npu = NativeBridge.npuActive(app.native)
            if (cancelRequested.get()) throw InterruptedException()
            val original = Songs.original(this, job.key)
            if (!original.isFile) error("找不到原曲檔")
            val stage = if (npu) "分離人聲 · NPU" else "分離人聲"
            val err = NativeBridge.separate(app.native, original.path, Songs.dir(this, job.key).path, ProgressListener { p ->
                report(stage, p)
            })
            SeparationStatus.send(this, job.key, when (err) {
                null -> SepState.Done((SystemClock.elapsedRealtime() - t0) / 1000f, npu)
                "cancelled" -> SepState.Failed("已取消")
                else -> SepState.Failed(err)
            })
        } catch (e: InterruptedException) {
            SeparationStatus.send(this, job.key, SepState.Failed("已取消"))
        } catch (e: Exception) {
            SeparationStatus.send(this, job.key, SepState.Failed(e.message ?: e.javaClass.simpleName))
        } finally {
            current = null
            if (wakeLock.isHeld) wakeLock.release()
            finishOne()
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
        queue.close()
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

        /** Main process: queue [key]; it is separated with the current NPU/CPU setting. */
        fun enqueue(context: Context, key: String, title: String) {
            SeparationStatus.titles[key] = title
            SeparationStatus.set(key, SepState.Running("排隊中", 0f))
            ContextCompat.startForegroundService(
                context,
                Intent(context, SeparationService::class.java).putExtra(EXTRA_KEY, key).putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_NPU, Settings.separationConfig(context)),
            )
        }

        /** Stops [key]: dropped from the queue if waiting, cancelled if running. */
        fun cancel(context: Context, key: String) {
            context.startService(Intent(context, SeparationService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_KEY, key))
        }
    }
}
