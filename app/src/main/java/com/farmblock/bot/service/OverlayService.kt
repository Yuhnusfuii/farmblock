package com.farmblock.bot.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.farmblock.bot.BotSettings
import com.farmblock.bot.MainActivity
import com.farmblock.bot.R
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Move
import com.farmblock.bot.vision.BoardRect
import com.farmblock.bot.vision.DebugRenderer
import com.farmblock.bot.vision.DetectedBoard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Foreground service that shows a draggable floating control panel (Auto / Step / Stop / Debug)
 * over the game, plus an optional full-screen, non-touchable debug overlay.
 */
class OverlayService : Service(), BotEngine.Ui {

    private lateinit var wm: WindowManager
    private lateinit var settings: BotSettings
    private lateinit var engine: BotEngine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    private var panel: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var debugView: DebugView? = null
    private lateinit var statusText: TextView
    private lateinit var debugButton: Button

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        settings = BotSettings(this)
        engine = BotEngine(settings, this, { BotAccessibilityService.instance })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startInForeground()
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (panel == null) {
            addDebugView()
            addPanel()
        }
        running = true
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        panel?.let { runCatching { wm.removeView(it) } }
        debugView?.let { runCatching { wm.removeView(it) } }
        panel = null; debugView = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ foreground notification

    private fun startInForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Farm Block Bot", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bot)
            .setContentTitle("Farm Block Bot")
            .setContentText("Floating controls are active / Bảng điều khiển nổi đang bật")
            .setContentIntent(open)
            .addAction(0, "Stop / Dừng", stop)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    // ------------------------------------------------------------------ views

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun addPanel() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8f).toInt(), dp(6f).toInt(), dp(8f).toInt(), dp(8f).toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(18f); setColor(0xE6212121.toInt()); setStroke(dp(1f).toInt(), 0x66FFFFFF)
            }
        }
        val handle = TextView(this).apply {
            text = "⠿ Farm Block Bot"
            setTextColor(Color.WHITE); textSize = 13f; gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(4f).toInt())
        }
        statusText = TextView(this).apply {
            text = "Ready / Sẵn sàng"
            setTextColor(0xFFB2FF59.toInt()); textSize = 11f; maxLines = 2; maxWidth = dp(220f).toInt()
            setPadding(0, 0, 0, dp(4f).toInt())
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
            text = label; textSize = 11f; isAllCaps = false; setTextColor(Color.WHITE)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
            background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(color) }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(4f).toInt() }
            setOnClickListener { onClick() }
        }
        row.addView(btn("▶ Auto", 0xFF2E7D32.toInt()) { launch { engine.autoSolve() } })
        row.addView(btn("⏭ Step", 0xFF1565C0.toInt()) { launch { engine.step() } })
        row.addView(btn("⏹ Stop", 0xFFC62828.toInt()) { stopJob() })
        debugButton = btn(debugLabel(), 0xFF6A1B9A.toInt()) { toggleDebug() }
        row.addView(debugButton)
        val close = btn("✕", 0xFF424242.toInt()) { stopSelf() }
        row.addView(close)

        root.addView(handle); root.addView(statusText); root.addView(row)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12f).toInt(); y = dp(120f).toInt()
        }

        // drag the pill by its handle
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; true }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - downX).toInt()
                    params.y = startY + (e.rawY - downY).toInt()
                    wm.updateViewLayout(root, params); true
                }
                MotionEvent.ACTION_UP -> abs(e.rawX - downX) > 5 || abs(e.rawY - downY) > 5
                else -> false
            }
        }
        wm.addView(root, params)
        panel = root
        panelParams = params
    }

    private fun addDebugView() {
        val v = DebugView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            // Android 12+ blocks touches that pass through another app's non-touchable window whose
            // opacity exceeds 0.8 ("untrusted touch"), so keep this full-screen layer at or below it.
            alpha = MAX_PASS_THROUGH_ALPHA
        }
        v.visibility = if (settings.debugOverlay) View.VISIBLE else View.GONE
        wm.addView(v, params)
        debugView = v
    }

    private fun debugLabel() = if (settings.debugOverlay) "🐞 On" else "🐞 Off"

    private fun toggleDebug() {
        settings.debugOverlay = !settings.debugOverlay
        debugButton.text = debugLabel()
        debugView?.visibility = if (settings.debugOverlay) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ jobs

    private fun launch(block: suspend () -> Unit) {
        if (job?.isActive == true) { status("⏳ Busy – press Stop first"); return }
        if (!BotAccessibilityService.isRunning) { status("⚠ Enable the Accessibility service"); return }
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                status("⏹ Stopped"); throw e
            } catch (t: Throwable) {
                status("❌ ${t.message}")
            }
        }
    }

    private fun stopJob() {
        job?.cancel()
        job = null
        status("⏹ Stopped / Đã dừng")
    }

    // ------------------------------------------------------------------ BotEngine.Ui

    override fun status(text: String) {
        scope.launch { if (::statusText.isInitialized) statusText.text = text }
    }

    override fun board(detected: DetectedBoard?, state: BoardState?, next: Move?) {
        scope.launch { debugView?.update(detected, state, next) }
    }

    override suspend fun beforeCapture(area: BoardRect?) = withContext(Dispatchers.Main) {
        // nothing of ours over the part that will be looked at → no need to hide it (saves time and flicker)
        if (area != null && !settings.debugOverlay && !panelCovers(area)) return@withContext
        debugView?.alpha = 0f
        panel?.alpha = 0f
        delay(120) // let the compositor drop our windows from the next frame
    }

    private fun panelCovers(area: BoardRect): Boolean {
        val v = panel ?: return false
        val at = IntArray(2).also(v::getLocationOnScreen)
        return at[0] < area.right && at[0] + v.width > area.left && at[1] < area.bottom && at[1] + v.height > area.top
    }

    override suspend fun afterCapture() = withContext(Dispatchers.Main) {
        debugView?.alpha = 1f
        panel?.alpha = 1f
    }

    /**
     * While a drag is injected: remove the full-screen debug layer from the input path entirely and
     * make the control panel non-touchable (and translucent enough not to count as an obscuring
     * window), so neither can swallow or block the gesture that the game should receive.
     */
    override suspend fun beforeGesture() = withContext(Dispatchers.Main) {
        debugView?.visibility = View.GONE
        setPanelTouchable(false)
        delay(GESTURE_WINDOW_SETTLE_MS) // let WindowManager apply the new input regions
    }

    override suspend fun afterGesture() = withContext(Dispatchers.Main) {
        setPanelTouchable(true)
        debugView?.visibility = if (settings.debugOverlay) View.VISIBLE else View.GONE
    }

    private fun setPanelTouchable(touchable: Boolean) {
        val v = panel ?: return
        val p = panelParams ?: return
        p.flags = if (touchable) p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        p.alpha = if (touchable) 1f else MAX_PASS_THROUGH_ALPHA
        runCatching { wm.updateViewLayout(v, p) }
    }

    /** Full-screen transparent view drawing the detection result in absolute screen coordinates. */
    private class DebugView(context: Context) : View(context) {
        private var detected: DetectedBoard? = null
        private var state: BoardState? = null
        private var next: Move? = null

        fun update(d: DetectedBoard?, s: BoardState?, n: Move?) {
            detected = d; state = s; next = n; invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val d = detected ?: return
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            DebugRenderer.draw(canvas, d, state ?: d.boardState, next, loc[0].toFloat(), loc[1].toFloat())
        }
    }

    companion object {
        private const val CHANNEL = "bot_overlay"
        private const val NOTIF_ID = 42
        private const val MAX_PASS_THROUGH_ALPHA = 0.8f
        private const val GESTURE_WINDOW_SETTLE_MS = 50L
        const val ACTION_STOP = "com.farmblock.bot.STOP"

        @Volatile
        var running = false
            private set

        fun start(context: Context) {
            context.startForegroundService(Intent(context, OverlayService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }
    }
}
