package com.farmblock.bot.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.farmblock.bot.vision.PixelImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Accessibility service that gives the bot "eyes and hands":
 *  - [capture]: screenshot via [AccessibilityService.takeScreenshot] (API 30+)
 *  - [drag]: single continuous drag stroke via [dispatchGesture]
 */
class BotAccessibilityService : AccessibilityService(), BotEngine.Device {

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

    override suspend fun screenshot(): PixelImage? {
        val bmp = capture() ?: return null
        return try { withContext(Dispatchers.Default) { PixelImage.fromBitmap(bmp) } } finally { bmp.recycle() }
    }

    override fun now(): Long = SystemClock.uptimeMillis()
    override suspend fun pause(ms: Long) = delay(ms)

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
     * Speed and corners: see [DragShape].
     */
    override suspend fun drag(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
        val metrics = resources.displayMetrics
        val shape = DragShape.of(points, durationMs, metrics.widthPixels.toFloat(), metrics.heightPixels.toFloat())
        val path = Path().apply {
            moveTo(shape.line[0].first, shape.line[0].second)
            for (k in 1 until shape.line.size) lineTo(shape.line[k].first, shape.line[k].second)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, shape.durationMs)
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

        @Volatile
        var instance: BotAccessibilityService? = null
            private set

        val isRunning: Boolean get() = instance != null
    }
}
