package com.sixgod.localai.service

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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sixgod.localai.MainActivity
import com.sixgod.localai.R

/**
 * Lightweight Foreground Service active ONLY while an LLM stream or server-side MCP task is running.
 * Runs with stopWithTask="false" so swiping the app card away or locking the screen does NOT abort
 * ongoing generation. Exits cleanly as soon as the reply completes and posts a completion notice
 * when the UI is detached.
 */
class GenerationService : Service() {

    companion object {
        const val CHANNEL_ID = "localai_generation"
        const val CHANNEL_DONE_ID = "localai_generation_done"
        const val NOTIFICATION_ID = 2101
        const val DONE_NOTIFICATION_ID = 2102
        const val ACTION_START = "com.sixgod.localai.action.START_GEN"
        const val ACTION_UPDATE = "com.sixgod.localai.action.UPDATE_GEN"
        const val ACTION_STOP_SERVICE = "com.sixgod.localai.action.STOP_SERVICE"
        const val ACTION_USER_CANCEL = "com.sixgod.localai.action.USER_CANCEL_GEN"
        const val EXTRA_STATUS = "status"

        fun start(context: Context, status: String) {
            val intent = Intent(context.applicationContext, GenerationService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_STATUS, status)
            }
            runCatching { ContextCompat.startForegroundService(context.applicationContext, intent) }
        }

        fun update(context: Context, status: String) {
            val intent = Intent(context.applicationContext, GenerationService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_STATUS, status)
            }
            runCatching { context.applicationContext.startService(intent) }
        }

        fun stop(context: Context) {
            runCatching { context.applicationContext.stopService(Intent(context.applicationContext, GenerationService::class.java)) }
        }

        fun notifyCompleted(context: Context, title: String, preview: String) {
            val appCtx = context.applicationContext
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_DONE_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_DONE_ID,
                    "AI 回复完成提醒",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "后台推理完成后提醒点击查看回复"
                }
                nm.createNotificationChannel(ch)
            }
            val openIntent = PendingIntent.getActivity(
                appCtx,
                2,
                Intent(appCtx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_DONE_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(preview.take(120))
                .setStyle(NotificationCompat.BigTextStyle().bigText(preview.take(260)))
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .build()
            runCatching { nm.notify(DONE_NOTIFICATION_ID, notif) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Intentionally do NOT cancel GenerationManager or stopSelf here:
        // keep running until the active reply finishes and persists to disk.
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_USER_CANCEL -> {
                GenerationManager.cancelActive(applicationContext)
                sendBroadcast(Intent(ACTION_USER_CANCEL).setPackage(packageName))
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val status = intent.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "正在生成回复…" }
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification(status))
                return START_NOT_STICKY
            }
            else -> {
                val status = intent?.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank { "正在后台持续推理…" }
                val notification = buildNotification(status)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                return START_NOT_STICKY
            }
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "AI 后台推理保活",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "仅在模型思考与流式生成期间显示，完成后自动消失"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, GenerationService::class.java).setAction(ACTION_USER_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Local AI 正在后台推理")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "停止生成", cancelIntent)
            .build()
    }
}
