package com.c2.companion.services

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.c2.companion.MainActivity
import com.c2.companion.mcp.C2McpServer
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tools.C2ToolRegistry

class C2ForegroundService : Service() {

    private var mcpServer: C2McpServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        val statusText = intent?.getStringExtra(EXTRA_STATUS)
            ?: "C2 ready · tap to open or Stop"
        val wantMic = intent?.getBooleanExtra(EXTRA_WITH_MIC, false) == true
        val startMcp = intent?.getBooleanExtra(EXTRA_START_MCP, false) == true

        ensureChannels(this)
        val notification = buildOngoingNotification(statusText)

        val fgsType = resolveFgsType(wantMic)
        runCatching {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
        }.onFailure {
            // Defensive fallback if OEM restricts microphone FGS in background launch
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(this, NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }

        if (startMcp && mcpServer == null) {
            val store = C2EncryptedStore(applicationContext)
            if (store.getMcpEnabled()) {
                val mem = C2MemoryRepository(store)
                val skills = C2SkillRepository(store)
                val tools = C2ToolRegistry(applicationContext, store, mem)
                mcpServer = C2McpServer(store, tools, skills).also { it.start() }
            }
        } else if (!startMcp && intent?.hasExtra(EXTRA_START_MCP) == true) {
            mcpServer?.stop()
            mcpServer = null
        }

        return START_STICKY
    }

    override fun onDestroy() {
        mcpServer?.stop()
        mcpServer = null
        super.onDestroy()
    }

    private fun stopSelfCleanly() {
        mcpServer?.stop()
        mcpServer = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun resolveFgsType(wantMic: Boolean): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0
        val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        return if (wantMic && hasMicPerm) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
    }

    private fun buildOngoingNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, C2ForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ONGOING_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("C2 Companion")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ONGOING_ID = "c2_foreground_quiet_v2"
        const val CHANNEL_ALERT_ID = "c2_task_updates_v1"
        const val NOTIF_ID = 2002
        const val TASK_NOTIF_BASE_ID = 3000
        const val ACTION_STOP = "com.c2.companion.STOP_FGS"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_WITH_MIC = "extra_with_mic"
        const val EXTRA_START_MCP = "extra_start_mcp"

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ONGOING_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ONGOING_ID,
                        "C2 Active Session",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        setShowBadge(false)
                    },
                )
            }
            if (nm.getNotificationChannel(CHANNEL_ALERT_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ALERT_ID,
                        "C2 Background Task Results",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            }
        }

        fun postTaskNotification(context: Context, title: String, message: String, taskId: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            ensureChannels(context)
            val openIntent = PendingIntent.getActivity(
                context,
                taskId.hashCode(),
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERT_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(message.take(180))
                .setStyle(NotificationCompat.BigTextStyle().bigText(message.take(500)))
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .build()
            nm.notify(TASK_NOTIF_BASE_ID + (taskId.hashCode() and 0x3FF), notif)
        }

        fun start(context: Context, status: String, withMic: Boolean = false, startMcp: Boolean = false) {
            val intent = Intent(context, C2ForegroundService::class.java).apply {
                putExtra(EXTRA_STATUS, status)
                putExtra(EXTRA_WITH_MIC, withMic)
                putExtra(EXTRA_START_MCP, startMcp)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, C2ForegroundService::class.java))
        }
    }
}
