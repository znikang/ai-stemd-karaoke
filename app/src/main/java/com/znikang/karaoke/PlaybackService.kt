package com.znikang.karaoke

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.session.MediaController
import android.media.session.MediaSession
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Keeps the song going when the app is in the background (home screen,
 * screen off) and puts its controls in the notification shade and on the
 * lock screen: 從頭唱, play / pause, 下一首, 原唱／伴唱. Everything goes
 * through the view model's MediaSession, so the shade, the lock screen,
 * Bluetooth and these buttons all do the same thing.
 */
class PlaybackService : Service() {

    /** What the notification shows. */
    data class NowPlaying(val title: String, val playing: Boolean, val hasVocals: Boolean, val vocalsOn: Boolean)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, "播放控制", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = token
        val now = now
        if (token == null || now == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val tc = MediaController(this, token).transportControls
        when (intent?.action) {
            ACT_PLAY -> tc.play()
            ACT_PAUSE -> tc.pause()
            ACT_RESTART -> tc.skipToPrevious()
            ACT_NEXT -> tc.skipToNext()
            ACT_VOCALS -> tc.sendCustomAction(CUSTOM_VOCALS, null)
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification(this, token, now), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification(this, token, now))
            }
        } catch (e: RuntimeException) {
            Log.w("Karaoke", "playback startForeground refused", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 2
        const val CUSTOM_VOCALS = "vocals"
        private const val ACT_PLAY = "play"
        private const val ACT_PAUSE = "pause"
        private const val ACT_RESTART = "restart"
        private const val ACT_NEXT = "next"
        private const val ACT_VOCALS = "vocals"

        @Volatile private var running = false
        @Volatile private var token: MediaSession.Token? = null
        @Volatile private var now: NowPlaying? = null

        /**
         * The song being sung changed (or its state): show it. Starts the
         * service the first time something plays; [np] null (nothing loaded,
         * app closed) takes the notification away.
         */
        fun update(c: Context, session: MediaSession, np: NowPlaying?) {
            token = session.sessionToken
            now = np
            if (np == null) {
                if (running) c.stopService(Intent(c, PlaybackService::class.java))
                return
            }
            if (running) {
                c.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(c, session.sessionToken, np))
            } else if (np.playing) {
                // Allowed while the app is in front; from the background (a headset) Android may refuse.
                try {
                    c.startForegroundService(Intent(c, PlaybackService::class.java))
                } catch (e: RuntimeException) {
                    Log.w("Karaoke", "playback service not started", e)
                }
            }
        }

        private fun notification(c: Context, token: MediaSession.Token, np: NowPlaying): Notification {
            fun act(action: String) = PendingIntent.getService(
                c, action.hashCode(), Intent(c, PlaybackService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            fun button(icon: Int, label: String, action: String) =
                Notification.Action.Builder(Icon.createWithResource(c, icon), label, act(action)).build()
            val open = PendingIntent.getActivity(
                c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val mode = when {
                !np.hasVocals -> "原曲"
                np.vocalsOn -> "原唱"
                else -> "伴唱"
            }
            val b = Notification.Builder(c, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_karaoke)
                .setContentTitle(np.title)
                .setContentText(mode)
                .setContentIntent(open)
                .setOngoing(np.playing)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(button(R.drawable.ic_replay, "從頭唱", ACT_RESTART))
                .addAction(
                    if (np.playing) button(R.drawable.ic_pause, "暫停", ACT_PAUSE)
                    else button(R.drawable.ic_play, "播放", ACT_PLAY),
                )
                .addAction(button(R.drawable.ic_next, "下一首", ACT_NEXT))
            if (np.hasVocals) {
                b.addAction(
                    if (np.vocalsOn) button(R.drawable.ic_mic, "原唱 → 伴唱", ACT_VOCALS)
                    else button(R.drawable.ic_mic_off, "伴唱 → 原唱", ACT_VOCALS),
                )
            }
            b.setStyle(Notification.MediaStyle().setMediaSession(token).setShowActionsInCompactView(0, 1, 2))
            return b.build()
        }
    }
}
