package com.c2.companion.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.c2.companion.MainActivity

/**
 * Lightweight native WindowManager floating pill (zero WebView, zero ComposeView,
 * zero full-screen transparent Activity) for 2 GB RAM devices.
 */
class C2OverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var pillView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        showPill()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        removePill()
        super.onDestroy()
    }

    private fun showPill() {
        if (pillView != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm

        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (7 * density).toInt()

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#E61B1230"))
            setStroke((1 * density).toInt(), Color.parseColor("#9333EA"))
            cornerRadius = 20f * density
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = bg
            setPadding(padH, padV, padH, padV)
            gravity = Gravity.CENTER_VERTICAL
        }

        val label = TextView(this).apply {
            text = "C2"
            setTextColor(Color.parseColor("#F5F3FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, (10 * density).toInt(), 0)
            setOnClickListener {
                startActivity(
                    Intent(this@C2OverlayService, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }

        val close = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#C084FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { stopSelf() }
        }

        container.addView(label)
        container.addView(close)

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
            x = (14 * density).toInt()
            y = (72 * density).toInt()
        }

        runCatching {
            wm.addView(container, params)
            pillView = container
        }.onFailure {
            stopSelf()
        }
    }

    private fun removePill() {
        val v = pillView ?: return
        pillView = null
        runCatching { windowManager?.removeView(v) }
    }

    companion object {
        const val ACTION_HIDE = "com.c2.companion.HIDE_OVERLAY"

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
