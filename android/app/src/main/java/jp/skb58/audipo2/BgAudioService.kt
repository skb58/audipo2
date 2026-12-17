package jp.skb58.audipo2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

class BgAudioService : Service() {

    companion object {
        const val CHANNEL_ID = "audipo2_bg_playback"
        const val NOTIF_ID = 2001

        const val ACTION_START = "jp.skb58.audipo2.ACTION_BG_START"
        const val ACTION_STOP = "jp.skb58.audipo2.ACTION_BG_STOP"

        // 通知バーのボタンから MainActivity へ送るアプリ内ブロードキャスト
        const val ACTION_NOTIF_PAUSE = "jp.skb58.audipo2.ACTION_NOTIF_PAUSE"
        const val ACTION_NOTIF_RESUME = "jp.skb58.audipo2.ACTION_NOTIF_RESUME"
        const val ACTION_NOTIF_REWIND = "jp.skb58.audipo2.ACTION_NOTIF_REWIND"
        const val ACTION_NOTIF_FORWARD = "jp.skb58.audipo2.ACTION_NOTIF_FORWARD"
        const val ACTION_NOTIF_DISMISS = "jp.skb58.audipo2.ACTION_NOTIF_DISMISS"

        const val EXTRA_TITLE = "title"
        const val EXTRA_SUBTITLE = "subtitle"

        @Volatile
        var isForeground: Boolean = false
            private set

        @Volatile
        private var activeInstance: BgAudioService? = null

        fun buildNotification(
            context: Context,
            isPlaying: Boolean,
            title: String,
            subtitle: String
        ): Notification {
            ensureChannel(context)

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val contentPendingIntent = PendingIntent.getActivity(context, 0, openIntent, piFlags)

            val rewindPi = actionBroadcast(context, ACTION_NOTIF_REWIND, 101, piFlags)
            val pausePi = actionBroadcast(context, ACTION_NOTIF_PAUSE, 102, piFlags)
            val resumePi = actionBroadcast(context, ACTION_NOTIF_RESUME, 103, piFlags)
            val forwardPi = actionBroadcast(context, ACTION_NOTIF_FORWARD, 104, piFlags)
            val dismissPi = actionBroadcast(context, ACTION_NOTIF_DISMISS, 105, piFlags)

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(
                    if (isPlaying) android.R.drawable.ic_media_play
                    else android.R.drawable.ic_media_pause
                )
                .setContentTitle(title.ifBlank { "Audipo2" })
                .setContentText(
                    if (isPlaying) subtitle.ifBlank { "バックグラウンド再生中" }
                    else "一時停止中"
                )
                .setContentIntent(contentPendingIntent)
                .setOngoing(isPlaying)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(android.R.drawable.ic_media_rew, "3秒戻る", rewindPi)

            if (isPlaying) {
                builder
                    .addAction(android.R.drawable.ic_media_pause, "一時停止", pausePi)
                    .addAction(android.R.drawable.ic_media_ff, "3秒進む", forwardPi)
            } else {
                builder
                    .setDeleteIntent(dismissPi)
                    .addAction(android.R.drawable.ic_media_play, "再開", resumePi)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "閉じる", dismissPi)
            }

            return builder.build()
        }

        fun updatePlayingNotification(context: Context, title: String, subtitle: String) {
            if (!isForeground) return
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(context, true, title, subtitle))
            } catch (_: Exception) {}
        }

        fun enterPausedState(context: Context, title: String, subtitle: String) {
            val inst = activeInstance
            if (inst != null) {
                inst.detachToPaused(title, subtitle)
            } else {
                try {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIF_ID, buildNotification(context, false, title, subtitle))
                } catch (_: Exception) {}
            }
        }

        fun dismiss(context: Context) {
            activeInstance?.stopForegroundAndSelf()
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIF_ID)
            } catch (_: Exception) {}
            try {
                context.stopService(Intent(context, BgAudioService::class.java))
            } catch (_: Exception) {}
        }

        private fun actionBroadcast(
            context: Context,
            action: String,
            reqCode: Int,
            flags: Int
        ): PendingIntent {
            val intent = Intent(action).setPackage(context.packageName)
            return PendingIntent.getBroadcast(context, reqCode, intent, flags)
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val ch = NotificationChannel(
                        CHANNEL_ID,
                        "バックグラウンド再生",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        setShowBadge(false)
                        setSound(null, null)
                        enableVibration(false)
                    }
                    nm.createNotificationChannel(ch)
                }
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Audipo2"
        val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE) ?: "バックグラウンド再生中"
        val notif = buildNotification(this, true, title, subtitle)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            isForeground = true
            acquireWakeLock()
        } catch (_: Exception) {
            stopForegroundAndSelf()
        }

        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopForegroundAndSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        isForeground = false
        releaseWakeLock()
        super.onDestroy()
    }

    private fun detachToPaused(title: String, subtitle: String) {
        isForeground = false
        releaseWakeLock()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_DETACH)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(this, false, title, subtitle))
        } catch (_: Exception) {}
        stopSelf()
    }

    private fun stopForegroundAndSelf() {
        isForeground = false
        releaseWakeLock()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Audipo2:BgPlaybackLock").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.let { wl ->
                if (!wl.isHeld) {
                    wl.acquire(6 * 60 * 60 * 1000L)
                }
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
    }
}
