package com.c2.companion.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.c2.companion.MainActivity
import com.c2.companion.R
import com.c2.companion.agent.C2AgentEventBus
import com.c2.companion.agent.C2RuntimeSnapshot
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.model.AssistantRunState
import com.c2.companion.model.GeminiLiveState
import com.c2.companion.model.GeminiTtsState
import com.c2.companion.model.MicOwnershipState
import com.c2.companion.model.VoiceMode
import com.c2.companion.model.WakeWordState
import com.c2.companion.perf.C2EffectiveTier
import com.c2.companion.perf.DevicePerformanceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sin

/**
 * Lightweight native WindowManager Aura-style C2 Overlay Service:
 * Component A: Floating Status Board (dark-purple glassmorphism, real-time agent status,
 *              concise explanation, and lightweight canvas waveform).
 * Component B: Draggable Floating Assistant Control (C2 icon, listening/speaking dot,
 *              current activity pill, Expand/Collapse, Pause/Resume, Close).
 *
 * Uses zero WebView and zero ComposeView so memory overhead stays minimal on 2 GB RAM.
 */
class C2OverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var rootContainer: LinearLayout? = null
    private var statusBoardView: LinearLayout? = null
    private var controlPillView: LinearLayout? = null

    private var indicatorDot: View? = null
    private var controlActivityText: TextView? = null
    private var expandBtn: TextView? = null
    private var pauseBtn: TextView? = null

    private var boardStatusTitle: TextView? = null
    private var boardExplanation: TextView? = null
    private var boardSubsystemsText: TextView? = null
    private var boardEngineBadge: TextView? = null
    private var boardWaveform: OverlayWaveformView? = null

    private var layoutParams: WindowManager.LayoutParams? = null
    private var isExpanded = true
    private var perfTier = C2EffectiveTier.BALANCED
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            isShowing.set(false)
            stopSelf()
            return
        }
        val store = C2EncryptedStore(applicationContext)
        perfTier = DevicePerformanceProfile.detect(applicationContext, store.getPerfMode()).effectiveTier

        buildAndAttachOverlay()
        isShowing.set(true)

        serviceScope.launch {
            C2RuntimeStateManager.state.collectLatest { st ->
                renderOverlayState(st)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_EXPAND -> {
                setBoardExpanded(true)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isShowing.set(false)
        serviceScope.cancel()
        removeOverlay()
        super.onDestroy()
    }

    private fun dp(value: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics,
        ).toInt()
    }

    private fun buildAndAttachOverlay() {
        if (rootContainer != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }

        // --- COMPONENT B: Compact Floating Assistant Control Capsule ---
        val pillBg = GradientDrawable().apply {
            setColor(Color.parseColor("#EB150B28"))
            setStroke(dp(1.2f), Color.parseColor("#A855F7"))
            cornerRadius = dp(24f).toFloat()
        }

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pillBg
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(8f).toFloat()
        }

        val iconView = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher_round)
            layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(this@C2OverlayService, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                }
            }
        }

        val dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#C084FC"))
        }
        val dot = View(this).apply {
            background = dotBg
            layoutParams = LinearLayout.LayoutParams(dp(8f), dp(8f)).apply {
                marginStart = dp(7f)
                marginEnd = dp(5f)
            }
        }
        indicatorDot = dot

        val activityLabel = TextView(this).apply {
            text = "C2 Ready"
            setTextColor(Color.parseColor("#F5F3FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(6f)
            }
        }
        controlActivityText = activityLabel

        val btnExpand = TextView(this).apply {
            text = "▾"
            setTextColor(Color.parseColor("#DDD6FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
            setOnClickListener { setBoardExpanded(!isExpanded) }
        }
        expandBtn = btnExpand

        val btnPause = TextView(this).apply {
            text = "⏸"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
            setOnClickListener { C2AgentEventBus.togglePause() }
        }
        pauseBtn = btnPause

        val btnClose = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#C084FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(6f), dp(2f), dp(4f), dp(2f))
            setOnClickListener { stopSelf() }
        }

        pill.addView(iconView)
        pill.addView(dot)
        pill.addView(activityLabel)
        pill.addView(btnExpand)
        pill.addView(btnPause)
        pill.addView(btnClose)
        controlPillView = pill

        // --- COMPONENT A: Floating Status Board (Dark Purple Glassmorphism) ---
        val boardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#EB170C2E"))
            setStroke(dp(1.2f), Color.parseColor("#9333EA"))
            cornerRadius = dp(18f).toFloat()
        }

        val boardWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt().coerceIn(dp(230f), dp(320f))
        val board = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boardBg
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            elevation = dp(10f).toFloat()
            layoutParams = LinearLayout.LayoutParams(boardWidth, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6f)
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val statusTxt = TextView(this).apply {
            text = "C2 is ready."
            setTextColor(Color.parseColor("#F5F3FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        boardStatusTitle = statusTxt

        val waveform = OverlayWaveformView(this, animationsEnabled = DevicePerformanceProfile.animationsEnabled(perfTier)).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(18f)).apply {
                marginStart = dp(8f)
            }
        }
        boardWaveform = waveform

        topRow.addView(statusTxt)
        topRow.addView(waveform)

        val explainTxt = TextView(this).apply {
            text = "Ready to assist you."
            setTextColor(Color.parseColor("#D8B4FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(3f)
            }
        }
        boardExplanation = explainTxt

        val subsystemsTxt = TextView(this).apply {
            text = "Assistant: Ready · Wake Word: Disabled\nLive: Disconnected · TTS: Ready · Mic: Available"
            setTextColor(Color.parseColor("#C4B5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4f)
            }
        }
        boardSubsystemsText = subsystemsTxt

        val engineTxt = TextView(this).apply {
            text = "Mode A · TTS · Aoede"
            setTextColor(Color.parseColor("#A78BFA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4f)
            }
        }
        boardEngineBadge = engineTxt

        board.addView(topRow)
        board.addView(explainTxt)
        board.addView(subsystemsTxt)
        board.addView(engineTxt)
        statusBoardView = board

        root.addView(pill)
        root.addView(board)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12f)
            y = dp(46f)
        }
        layoutParams = params

        // Draggable pill container so user can reposition anywhere out of the way
        attachDragBehavior(pill, params, wm, root)

        runCatching {
            wm.addView(root, params)
            rootContainer = root
            root.alpha = 0f
            root.translationY = -dp(12f).toFloat()
            root.animate().alpha(1f).translationY(0f).setDuration(200L).start()
        }.onFailure {
            isShowing.set(false)
            stopSelf()
        }
    }

    private fun attachDragBehavior(
        dragTarget: View,
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        root: View,
    ) {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        dragTarget.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - event.rawX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        moved = true
                        params.x = (initialX + dx).coerceAtLeast(0)
                        params.y = (initialY + dy).coerceIn(dp(24f), resources.displayMetrics.heightPixels - dp(120f))
                        runCatching { wm.updateViewLayout(root, params) }
                    }
                    moved
                }
                MotionEvent.ACTION_UP -> moved
                else -> false
            }
        }
    }

    private fun setBoardExpanded(expanded: Boolean) {
        isExpanded = expanded
        val board = statusBoardView ?: return
        expandBtn?.text = if (expanded) "▾" else "▸"
        if (expanded) {
            board.visibility = View.VISIBLE
            board.alpha = 0f
            board.translationY = -dp(6f).toFloat()
            board.animate().alpha(1f).translationY(0f).setDuration(160L).start()
            boardWaveform?.setPausedByVisibility(false)
        } else {
            boardWaveform?.setPausedByVisibility(true)
            board.animate().alpha(0f).translationY(-dp(6f).toFloat()).setDuration(130L).withEndAction {
                if (!isExpanded) board.visibility = View.GONE
            }.start()
        }
    }

    private fun renderOverlayState(st: C2RuntimeSnapshot) {
        val compactTag = when {
            st.isPaused -> "Paused"
            st.geminiLiveState == GeminiLiveState.CONNECTED && st.geminiTtsState == GeminiTtsState.SPEAKING -> "Live · Speaking"
            st.geminiLiveState == GeminiLiveState.CONNECTED -> "Live · Listening"
            st.geminiLiveState == GeminiLiveState.CONNECTING || st.geminiLiveState == GeminiLiveState.RECONNECTING -> "Live Connecting"
            st.geminiLiveState == GeminiLiveState.ERROR -> "Live Error"
            st.geminiTtsState == GeminiTtsState.SPEAKING -> "TTS Speaking"
            st.micState == MicOwnershipState.IN_USE_VOICE_COMMAND -> "Listening"
            st.assistantState == AssistantRunState.BUSY -> st.assistantSubStatus.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
            st.assistantState == AssistantRunState.ERROR -> "Error"
            st.wakeWordState == WakeWordState.ACTIVE -> "Wake Active"
            else -> "Ready"
        }
        controlActivityText?.text = compactTag
        pauseBtn?.text = if (st.isPaused) "▶" else "⏸"

        val dotColor = when {
            st.isPaused -> "#FBBF24"
            st.geminiLiveState == GeminiLiveState.ERROR || st.assistantState == AssistantRunState.ERROR -> "#F87171"
            st.geminiLiveState == GeminiLiveState.CONNECTED -> "#34D399"
            st.geminiTtsState == GeminiTtsState.SPEAKING -> "#34D399"
            st.micState == MicOwnershipState.IN_USE_VOICE_COMMAND -> "#38BDF8"
            st.wakeWordState == WakeWordState.PERMISSION_REQUIRED || st.micState == MicOwnershipState.PERMISSION_REQUIRED -> "#FBBF24"
            st.wakeWordState == WakeWordState.ACTIVE -> "#34D399"
            st.assistantState == AssistantRunState.BUSY -> "#C084FC"
            else -> "#A78BFA"
        }
        (indicatorDot?.background as? GradientDrawable)?.setColor(Color.parseColor(dotColor))

        boardStatusTitle?.text = "${st.assistantHeadline} (${st.assistantState.label})"
        boardExplanation?.text = when {
            st.geminiLiveState == GeminiLiveState.ERROR -> st.geminiLiveDetail
            st.geminiLiveState == GeminiLiveState.CONNECTED -> st.geminiLiveDetail
            else -> st.assistantExplanation
        }
        boardSubsystemsText?.text = buildString {
            append("Wake: ${st.wakeWordState.label} · Live: ${st.geminiLiveState.label}\n")
            append("TTS: ${st.geminiTtsState.label} · Mic: ${st.micState.label}")
        }
        boardEngineBadge?.text = buildString {
            append("${st.voiceMode.shortLabel} · ${st.selectedVoiceName} · ${st.activeChatModel}")
            st.systemModelNotice?.let { append(" (${it.category})") }
        }

        val signalActive = st.micState == MicOwnershipState.IN_USE_GEMINI_LIVE ||
            st.micState == MicOwnershipState.IN_USE_VOICE_COMMAND ||
            st.geminiTtsState == GeminiTtsState.SPEAKING ||
            st.assistantState == AssistantRunState.BUSY
        boardWaveform?.updateSignal(
            active = signalActive,
            level = st.audioLevel,
        )
    }

    private fun removeOverlay() {
        boardWaveform?.setPausedByVisibility(true)
        val v = rootContainer ?: return
        rootContainer = null
        runCatching { windowManager?.removeView(v) }
    }

    companion object {
        const val ACTION_HIDE = "com.c2.companion.HIDE_OVERLAY"
        const val ACTION_EXPAND = "com.c2.companion.EXPAND_OVERLAY"
        val isShowing = AtomicBoolean(false)

        fun show(context: Context) {
            if (Settings.canDrawOverlays(context)) {
                context.startService(Intent(context, C2OverlayService::class.java))
            }
        }

        fun hide(context: Context) {
            context.stopService(Intent(context, C2OverlayService::class.java))
        }
    }
}

/**
 * Lightweight 6-bar Canvas waveform View that drives real-time audio/activity
 * pulses without allocating objects in onDraw and pauses frame ticks when hidden.
 */
private class OverlayWaveformView(
    context: Context,
    private val animationsEnabled: Boolean,
) : View(context) {

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C084FC")
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private var signalActive = false
    private var signalLevel = 0f
    private var paused = false
    private var phase = 0f
    private var tickScheduled = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!signalActive || paused || !animationsEnabled) {
                tickScheduled = false
                invalidate()
                return
            }
            phase += 0.28f
            invalidate()
            postDelayed(this, 65L)
        }
    }

    fun updateSignal(active: Boolean, level: Float) {
        signalActive = active
        signalLevel = level.coerceIn(0f, 1f)
        if (active && !paused && animationsEnabled) {
            if (!tickScheduled) {
                tickScheduled = true
                post(tickRunnable)
            }
        } else {
            invalidate()
        }
    }

    fun setPausedByVisibility(isPaused: Boolean) {
        paused = isPaused
        if (isPaused) {
            removeCallbacks(tickRunnable)
            tickScheduled = false
        } else if (signalActive && animationsEnabled && !tickScheduled) {
            tickScheduled = true
            post(tickRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tickRunnable)
        tickScheduled = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = 6
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val slot = w / count
        val barWidth = slot * 0.52f
        barPaint.color = if (signalActive) Color.parseColor("#34D399") else Color.parseColor("#6D28D9")

        val baseAmp = if (signalActive) (0.28f + signalLevel * 0.72f) else 0.14f
        for (i in 0 until count) {
            val wave = if (signalActive && animationsEnabled) {
                0.5f + 0.5f * sin((phase + i * 0.85f).toDouble()).toFloat()
            } else {
                0.5f
            }
            val barH = (h * (0.2f + baseAmp * wave * 0.8f)).coerceIn(4f, h)
            val left = i * slot + (slot - barWidth) / 2f
            val top = (h - barH) / 2f
            barRect.set(left, top, left + barWidth, top + barH)
            canvas.drawRoundRect(barRect, barWidth / 2f, barWidth / 2f, barPaint)
        }
    }
}
