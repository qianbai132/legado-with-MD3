package io.legado.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import io.legado.app.R
import io.legado.app.constant.NotificationId
import io.legado.app.help.ai.AiTaskKeepAlive
import io.legado.app.ui.main.MainActivity
import io.legado.app.utils.startForegroundServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * AI 任务前台保活服务。生成任务运行在 application 级协程中，本服务提供常驻通知 +
 * 部分 WakeLock，使用户最小化对话窗 / 切到别的 App / 锁屏后，AI 生成仍继续进行。
 * 通知栏实时显示流式进度；点通知回到 App。
 */
class AiChatGenerationService : android.app.Service() {

    companion object {
        const val CHANNEL_ID = "channel_ai_chat_generation"
        const val ACTION_REFRESH = "io.legado.app.action.AI_TASK_REFRESH"
        const val ACTION_STOP = "io.legado.app.action.AI_TASK_STOP"
        private const val EXTRA_TITLE = "aiChatGenTitle"

        @Deprecated("使用 AiTaskKeepAlive.retain 代替，支持实时进度")
        fun start(context: Context, title: String) {
            val intent = Intent(context, AiChatGenerationService::class.java).apply {
                action = ACTION_REFRESH
                putExtra(EXTRA_TITLE, title)
            }
            runCatching { context.startForegroundServiceCompat(intent) }
        }

        @Deprecated("使用 AiTaskKeepAlive.release 代替")
        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, AiChatGenerationService::class.java).apply { action = ACTION_STOP }
                )
            }
        }

        fun refresh(context: Context) {
            runCatching {
                context.startForegroundServiceCompat(
                    Intent(context, AiChatGenerationService::class.java).apply { action = ACTION_REFRESH }
                )
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.ai_task_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(): android.app.Notification {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val openIntent = PendingIntent.getActivity(
            this, 0, MainActivity.createLauncherIntent(this), flags
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AiChatGenerationService::class.java).apply { action = ACTION_STOP },
            flags,
        )
        val tasks = AiTaskKeepAlive.activeTaskSnapshot()
        val count = tasks.size.coerceAtLeast(1)
        val title = if (count > 1) {
            getString(R.string.ai_task_running_multi, count)
        } else {
            AiTaskKeepAlive.title
        }
        val text = if (count > 1) {
            tasks.take(3).joinToString("\n") { "${it.title}：${it.displayText}" }
        } else {
            AiTaskKeepAlive.content
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_network_check)
            .setContentTitle(title)
            .setContentText(text.lineSequence().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.drawable.ic_stop_black_24dp, getString(R.string.stop), stopIntent)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (AiTaskKeepAlive.activeCount == 0) stopSelfSafely()
            }
            else -> {
                if (!foregroundStarted) {
                    startForeground(NotificationId.AiChatGeneration, buildNotification())
                    foregroundStarted = true
                } else {
                    runCatching {
                        getSystemService(NotificationManager::class.java)
                            .notify(NotificationId.AiChatGeneration, buildNotification())
                    }
                }
                acquireWakeLock()
            }
        }
        return START_STICKY
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "legado:AiChatGeneration"
        ).apply { setReferenceCounted(false); acquire(10 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun stopSelfSafely() {
        scope.launch {
            releaseWakeLock()
            foregroundStarted = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): android.os.IBinder? = null
}
