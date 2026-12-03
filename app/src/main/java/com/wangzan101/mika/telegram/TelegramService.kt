package com.wangzan101.mika.telegram

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.enterForeground
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.TaskService

/** Keeps Telegram Bot API long-polling alive in the foreground; tasks run in [TaskService]. */
class TelegramService : Service() {
    private val runtime get() = (application as MikaApp).telegram

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        TaskService.ensureChannels(this)
        if (intent?.action == ACTION_TURN_OFF && !FeatureFlags.get(this).quitRequested()) {
            runtime.setEnabled(false)
        }
        val foreground = enterForeground(
            NOTIFICATION_ID,
            onFailure = { Log.w("MikaTelegram", "Telegram service could not enter the foreground", it) },
        ) { notification() }
        if (!foreground || FeatureFlags.get(this).quitRequested() || !runtime.sync()) {
            runtime.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runtime.stop()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val off = PendingIntent.getService(
            this,
            1,
            Intent(this, TelegramService::class.java).setAction(ACTION_TURN_OFF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, TaskService.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr(R.string.telegram_notif_title))
            .setContentText(tr(R.string.telegram_notif_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(TaskService.openApp(this))
            .addAction(Notification.Action.Builder(null, tr(R.string.telegram_turn_off), off).build())
            .build()
    }

    companion object {
        const val ACTION_TURN_OFF = "com.wangzan101.mika.telegram.TURN_OFF"
        /** Distinct from McpService (30_001), ChatGptSignInService (30_002), and WechatService (30_003). */
        internal const val NOTIFICATION_ID = 30_004
    }
}
