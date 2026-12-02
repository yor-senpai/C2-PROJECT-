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
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.WakeWordState
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.Person
import com.c2.companion.logging.C2Logger
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tools.C2ToolRegistry
import com.c2.companion.voice.C2WakeWordEngine
import java.util.concurrent.atomic.AtomicBoolean

class C2ForegroundService : Service() {

    private var mcpServer: C2McpServer? = null
    private var wakeWordEngine: C2WakeWordEngine? = null
    private val wakeLockHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var liveActive: Boolean = false

    @Volatile
    private var liveMuted: Boolean = false

    @Volatile
    private var lastWakeEnabled: Boolean = false

    @Volatile
    private var lastMcpEnabled: Boolean = false

    private val wakeLockRenewRunnable = object : Runnable {
        override fun run() {
            if (liveActive) {
                acquireOrRenewWakeLock()
                wakeLockHandler.postDelayed(this, WAKE_LOCK_RENEW_INTERVAL_MS)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning.set(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                val toggled = onToggleLiveMuteRequested?.invoke() ?: !liveMuted
                liveMuted = toggled
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIF_ID, buildOngoingNotification("C2 Live", lastWakeEnabled))
                return START_STICKY
            }
            ACTION_END_LIVE -> {
                liveActive = false
                liveMuted = false
                releaseWakeLock()
                onEndLiveRequested?.invoke()
                if (!lastWakeEnabled && !lastMcpEnabled) {
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIF_ID, buildOngoingNotification("C2 Companion", lastWakeEnabled))
                return START_STICKY
            }
        }

        val store = C2EncryptedStore(applicationContext)
        val wakeEnabled = if (intent?.hasExtra(EXTRA_WAKE_WORD) == true) {
            intent.getBooleanExtra(EXTRA_WAKE_WORD, false)
        } else {
            store.getWakeWordEnabled()
        }
        val startMcp = if (intent?.hasExtra(EXTRA_START_MCP) == true) {
            intent.getBooleanExtra(EXTRA_START_MCP, false)
        } else {
            store.getMcpEnabled()
        }
        if (intent?.hasExtra(EXTRA_LIVE_ACTIVE) == true) {
            liveActive = intent.getBooleanExtra(EXTRA_LIVE_ACTIVE, false)
        }
        if (intent?.hasExtra(EXTRA_LIVE_MUTED) == true) {
            liveMuted = intent.getBooleanExtra(EXTRA_LIVE_MUTED, false)
        }
        lastWakeEnabled = wakeEnabled
        lastMcpEnabled = startMcp
        val wantMic = (intent?.getBooleanExtra(EXTRA_WITH_MIC, false) == true) || wakeEnabled || liveActive

        val statusText = intent?.getStringExtra(EXTRA_STATUS) ?: buildString {
            append("C2 Companion")
            if (wakeEnabled) append(" · Mic Listening ('Hey C2')")
            if (startMcp) append(" · MCP")
        }

        ensureChannels(this)
        if (liveActive) {
            acquireOrRenewWakeLock()
            wakeLockHandler.removeCallbacks(wakeLockRenewRunnable)
            wakeLockHandler.postDelayed(wakeLockRenewRunnable, WAKE_LOCK_RENEW_INTERVAL_MS)
        } else {
            releaseWakeLock()
        }

        val notification = buildOngoingNotification(statusText, wakeEnabled)

        val fgsType = resolveFgsType(wantMic)
        runCatching {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
        }.onFailure {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(this, NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }
        C2Logger.d(TAG, "ForegroundService updated (live=$liveActive, muted=$liveMuted, wake=$wakeEnabled, mcp=$startMcp)")

        if (startMcp && mcpServer == null && store.getMcpEnabled()) {
            val mem = C2MemoryRepository(store)
            val skills = C2SkillRepository(store)
            val tools = C2ToolRegistry(applicationContext, store, mem)
            mcpServer = C2McpServer(store, tools, skills).also { it.start() }
        } else if (!startMcp) {
            mcpServer?.stop()
            mcpServer = null
        }

        if (wakeEnabled) {
            if (wakeWordEngine == null) {
                wakeWordEngine = C2WakeWordEngine(
                    context = applicationContext,
                    onWakeDetected = { trailing ->
                        postWakeAlertNotification(applicationContext, trailing)
                        onWakePhraseTriggered?.invoke(trailing) ?: run {
                            val launch = Intent(this, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                .putExtra(EXTRA_WAKE_COMMAND, trailing)
                                .putExtra(EXTRA_WAKE_TRIGGERED, true)
                            runCatching { startActivity(launch) }
                        }
                    },
                )
            }
            val curWake = wakeWordEngine?.currentState()
            if (curWake == WakeWordState.DISABLED || curWake == WakeWordState.ERROR || curWake == WakeWordState.PERMISSION_REQUIRED || curWake == null) {
                wakeWordEngine?.start()
            }
        } else {
            wakeWordEngine?.stop()
            wakeWordEngine = null
        }

        return START_STICKY
    }

    override fun onDestroy() {
        isRunning.set(false)
        liveActive = false
        releaseWakeLock()
        wakeWordEngine?.stop()
        wakeWordEngine = null
        mcpServer?.stop()
        mcpServer = null
        super.onDestroy()
    }

    private fun stopSelfCleanly() {
        isRunning.set(false)
        liveActive = false
        releaseWakeLock()
        wakeWordEngine?.stop()
        wakeWordEngine = null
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

    private fun acquireOrRenewWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        runCatching {
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "C2Companion:VoiceWakeLock").also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
            if (wl.isHeld) {
                wl.release()
            }
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLockHandler.removeCallbacks(wakeLockRenewRunnable)
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun buildLiveCallNotification(isMuted: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val muteIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, C2ForegroundService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val endIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, C2ForegroundService::class.java).setAction(ACTION_END_LIVE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val caller = Person.Builder()
            .setName(if (isMuted) "C2 Live (Muted)" else "C2 Live Voice")
            .setImportant(true)
            .build()
        return NotificationCompat.Builder(this, CHANNEL_ONGOING_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (isMuted) "C2 Live · Mic Muted" else "C2 Live · Listening")
            .setContentText("Tap to return to C2 conversation")
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(caller, endIntent))
            .setUsesChronometer(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(openIntent)
            .addAction(0, if (isMuted) "Unmute" else "Mute", muteIntent)
            .build()
    }

    private fun buildOngoingNotification(statusText: String, wakeActive: Boolean): Notification {
        if (liveActive) {
            return buildLiveCallNotification(liveMuted)
        }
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
            .setContentTitle(if (wakeActive) "C2 · Mic Active ('Hey C2')" else "C2 Companion")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "C2ForegroundSvc"
        const val CHANNEL_ONGOING_ID = "c2_foreground_quiet_v2"
        const val CHANNEL_ALERT_ID = "c2_task_updates_v1"
        const val WAKE_ALERT_CHANNEL_ID = "c2_wake_alert_v1"
        const val NOTIF_ID = 2002
        const val WAKE_ALERT_NOTIF_ID = 2003
        const val TASK_NOTIF_BASE_ID = 3000
        const val WAKE_LOCK_TIMEOUT_MS = 1_860_000L // 31 min
        const val WAKE_LOCK_RENEW_INTERVAL_MS = 1_800_000L // 30 min (Rox VoiceAssistantService pattern)
        const val ACTION_STOP = "com.c2.companion.STOP_FGS"
        const val ACTION_TOGGLE_MUTE = "com.c2.companion.TOGGLE_LIVE_MUTE"
        const val ACTION_END_LIVE = "com.c2.companion.END_LIVE"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_WITH_MIC = "extra_with_mic"
        const val EXTRA_START_MCP = "extra_start_mcp"
        const val EXTRA_WAKE_WORD = "extra_wake_word"
        const val EXTRA_WAKE_TRIGGERED = "extra_wake_triggered"
        const val EXTRA_WAKE_COMMAND = "extra_wake_command"
        const val EXTRA_LIVE_ACTIVE = "extra_live_active"
        const val EXTRA_LIVE_MUTED = "extra_live_muted"

        val isRunning = AtomicBoolean(false)

        @Volatile
        var onWakePhraseTriggered: ((trailingCommand: String?) -> Unit)? = null

        @Volatile
        var onToggleLiveMuteRequested: (() -> Boolean)? = null

        @Volatile
        var onEndLiveRequested: (() -> Unit)? = null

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
            if (nm.getNotificationChannel(WAKE_ALERT_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        WAKE_ALERT_CHANNEL_ID,
                        "C2 Wake Alerts",
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
        }

        fun postWakeAlertNotification(context: Context, command: String?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            ensureChannels(context)
            val openIntent = PendingIntent.getActivity(
                context,
                WAKE_ALERT_NOTIF_ID,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_WAKE_COMMAND, command)
                    .putExtra(EXTRA_WAKE_TRIGGERED, true),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notif = NotificationCompat.Builder(context, WAKE_ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Hey C2 Heard")
                .setContentText(command?.takeIf { it.isNotBlank() } ?: "Tap to talk to C2")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setTimeoutAfter(8000L)
                .setContentIntent(openIntent)
                .build()
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.notify(WAKE_ALERT_NOTIF_ID, notif)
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
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERT_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .build()
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.notify(TASK_NOTIF_BASE_ID + (taskId.hashCode() and 0x0FFF), notif)
        }

        fun start(
            context: Context,
            status: String = "C2 active",
            withMic: Boolean = false,
            startMcp: Boolean = false,
            wakeWord: Boolean = false,
            liveActive: Boolean? = null,
            liveMuted: Boolean? = null,
        ) {
            val intent = Intent(context, C2ForegroundService::class.java)
                .putExtra(EXTRA_STATUS, status)
                .putExtra(EXTRA_WITH_MIC, withMic)
                .putExtra(EXTRA_START_MCP, startMcp)
                .putExtra(EXTRA_WAKE_WORD, wakeWord)
            if (liveActive != null) {
                intent.putExtra(EXTRA_LIVE_ACTIVE, liveActive)
            }
            if (liveMuted != null) {
                intent.putExtra(EXTRA_LIVE_MUTED, liveMuted)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun syncLiveCallNotification(context: Context, active: Boolean, muted: Boolean = false) {
            val store = C2EncryptedStore(context.applicationContext)
            if (!active && !store.getBackgroundServiceEnabled() && !store.getWakeWordEnabled() && !store.getMcpEnabled()) {
                stop(context)
                return
            }
            start(
                context = context,
                status = if (active) (if (muted) "C2 Live · Muted" else "C2 Live · Listening") else "C2 Companion",
                withMic = active || store.getWakeWordEnabled(),
                startMcp = store.getMcpEnabled(),
                wakeWord = store.getWakeWordEnabled(),
                liveActive = active,
                liveMuted = muted,
            )
        }

        fun stop(context: Context) {
            C2RuntimeStateManager.updateWakeWord(WakeWordState.DISABLED, "Disabled")
            if (isRunning.get()) {
                val intent = Intent(context, C2ForegroundService::class.java).setAction(ACTION_STOP)
                runCatching { context.startService(intent) }
            }
        }
    }
}
