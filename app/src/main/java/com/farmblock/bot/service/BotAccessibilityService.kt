package com.farmblock.bot.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlin.math.max

/**
 * Accessibility service that gives the bot "eyes and hands":
 *  - [capture]: screenshot via [AccessibilityService.takeScreenshot] (API 30+)
 *  - [drag]: single continuous drag stroke via [dispatchGesture]
 */
class BotAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Takes a screenshot of the default display as a software ARGB_8888 bitmap, or null on failure. */
    suspend fun capture(): Bitmap? {
        repeat(10) { attempt ->
            val result = captureOnce()
            if (result.first != null) return result.first
            // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT (333 ms between screenshots, 1 s on Android 11)
            Log.w(TAG, "takeScreenshot failed (code ${result.second}), attempt $attempt")
            delay(120)
        }
        return null
    }

    private suspend fun captureOnce(): Pair<Bitmap?, Int> = suspendCancellableCoroutine { cont ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                val bmp = try {
                    val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                    val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    soft
                } catch (t: Throwable) {
                    Log.e(TAG, "screenshot conversion failed", t); null
                } finally {
                    screenshot.hardwareBuffer.close()
                }
                if (cont.isActive) cont.resume(bmp to 0)
            }

            override fun onFailure(errorCode: Int) {
                if (cont.isActive) cont.resume(null to errorCode)
            }
        })
    }

    /**
     * Drags along [points] (x to y; straight lines between them) as ONE continuous stroke in ONE [dispatchGesture]
     * call, so the game sees a single uninterrupted DOWN → MOVE… → UP sequence. (Splitting the
     * gesture into a held stroke + continued stroke leaves an IPC gap between the two dispatches,
     * which real games treat as a tap and release/cancel the drag.)
     *
     * The duration is stretched for long drags (exits) so the finger never outruns the game's touch
     * tracking: at least ~1.5 px/ms, clamped to [MIN_DRAG_MS]..[MAX_DRAG_MS]
     * (paths around corners may take longer, they never go faster than that speed).
     */
    suspend fun drag(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val pts = points.mapIndexed { i, (x, y) -> if (i == 0) x to y else x.coerceIn(1f, w - 1f) to y.coerceIn(1f, h - 1f) }
        val legs = pts.zipWithNext()
        val travelMs = (legs.sumOf { (a, b) -> hypot(b.first - a.first, b.second - a.second).toDouble() } / 1.5).toLong()
        val longest = if (legs.size > 1) max(MAX_DRAG_MS, travelMs) else MAX_DRAG_MS
        val actualDurationMs = max(durationMs, travelMs).coerceIn(MIN_DRAG_MS, longest)
        val path = Path().apply {
            moveTo(pts[0].first, pts[0].second)
            // intermediate points → smooth, constant-speed motion with plenty of MOVE events
            val steps = 12
            for ((a, b) in legs) for (i in 1..steps) {
                val t = i / steps.toFloat()
                lineTo(a.first + (b.first - a.first) * t, a.second + (b.second - a.second) * t)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, actualDurationMs)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatch(gesture: GestureDescription): Boolean = suspendCancellableCoroutine { cont ->
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        }, mainHandler)
        if (!ok && cont.isActive) cont.resume(false)
    }

    companion object {
        private const val TAG = "FarmBlockBot"
        private const val MIN_DRAG_MS = 250L
        private const val MAX_DRAG_MS = 1100L

        @Volatile
        var instance: BotAccessibilityService? = null
            private set

        val isRunning: Boolean get() = instance != null
    }
}
