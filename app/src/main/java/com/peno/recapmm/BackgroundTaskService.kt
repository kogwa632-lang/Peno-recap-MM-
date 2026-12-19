package com.peno.recapmm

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
import androidx.core.content.ContextCompat

class BackgroundTaskService : Service() {

    companion object {
        const val CHANNEL_ID = "peno_bg_channel"
        const val NOTI_ID = 7001
        const val DONE_NOTI_ID = 7002

        const val ACTION_START = "com.peno.recapmm.BG_START"
        const val ACTION_UPDATE = "com.peno.recapmm.BG_UPDATE"
        const val ACTION_FINISH = "com.peno.recapmm.BG_FINISH"
        const val ACTION_STOP = "com.peno.recapmm.BG_STOP"

        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_MAX = "max"

        fun start(context: Context, title: String, text: String, progress: Int = 0, max: Int = 100) {
            val i = Intent(context, BackgroundTaskService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_PROGRESS, progress)
                putExtra(EXTRA_MAX, max)
            }
            try { ContextCompat.startForegroundService(context, i) } catch (_: Exception) {}
        }

        fun update(context: Context, title: String, text: String, progress: Int, max: Int = 100) {
            val i = Intent(context, BackgroundTaskService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_PROGRESS, progress)
                putExtra(EXTRA_MAX, max)
            }
            try { context.startService(i) } catch (_: Exception) {}
        }

        fun finish(context: Context, title: String, text: String) {
            val i = Intent(context, BackgroundTaskService::class.java).apply {
                action = ACTION_FINISH
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
            }
            try { context.startService(i) } catch (_: Exception) {}
        }

        fun stop(context: Context) {
            val i = Intent(context, BackgroundTaskService::class.java).apply {
                action = ACTION_STOP
            }
            try { context.startService(i) } catch (_: Exception) {}
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_STOP
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "PENO"
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "လုပ်ဆောင်နေပါသည်..."
        val progress = intent?.getIntExtra(EXTRA_PROGRESS, 0) ?: 0
        val max = intent?.getIntExtra(EXTRA_MAX, 100) ?: 100

        when (action) {
            ACTION_START -> {
                acquireWakeLock()
                val noti = buildProgressNotification(title, text, progress, max)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTI_ID, noti, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTI_ID, noti)
                }
            }
            ACTION_UPDATE -> {
                acquireWakeLock()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTI_ID, buildProgressNotification(title, text, progress, max))
            }
            ACTION_FINISH -> {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(DONE_NOTI_ID, buildDoneNotification(title, text))
                stopSelf()
            }
            ACTION_STOP -> {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "peno:bg_task").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(30 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Background Tasks",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows on-device processing and upload progress."
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this, 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildProgressNotification(title: String, text: String, progress: Int, max: Int): Notification {
        val safeMax = if (max <= 0) 100 else max
        val safeProg = progress.coerceIn(0, safeMax)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(safeMax, safeProg, max <= 0)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun buildDoneNotification(title: String, text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
