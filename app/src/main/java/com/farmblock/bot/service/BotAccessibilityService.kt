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

/**
 * Accessibility service that gives the bot "eyes and hands":
 *  - [capture]: screenshot via [AccessibilityService.takeScreenshot] (API 30+)
 *  - [drag]: smooth drag gesture via [dispatchGesture]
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
        repeat(3) { attempt ->
            val result = captureOnce()
            if (result.first != null) return result.first
            // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT → wait and retry
            Log.w(TAG, "takeScreenshot failed (code ${result.second}), attempt $attempt")
            delay(400)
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
     * Drags from (startX, startY) to (endX, endY) in [durationMs]. A short press-and-hold at the
     * start makes the game register the touch before the block starts moving.
     */
    suspend fun drag(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): Boolean {
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val ex = endX.coerceIn(1f, w - 1f)
        val ey = endY.coerceIn(1f, h - 1f)
        val path = Path().apply {
            moveTo(startX, startY)
            // a few intermediate points → smooth, constant-speed motion
            val steps = 8
            for (i in 1..steps) {
                val t = i / steps.toFloat()
                lineTo(startX + (ex - startX) * t, startY + (ey - startY) * t)
            }
        }
        val hold = Path().apply { moveTo(startX, startY); lineTo(startX + 0.5f, startY + 0.5f) }
        val holdStroke = GestureDescription.StrokeDescription(hold, 0, HOLD_MS, true)
        val moveStroke = holdStroke.continueStroke(path, 0, durationMs.coerceAtLeast(50), false)

        if (!dispatch(GestureDescription.Builder().addStroke(holdStroke).build())) {
            // fall back to a single stroke
            val single = GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(50))
            return dispatch(GestureDescription.Builder().addStroke(single).build())
        }
        return dispatch(GestureDescription.Builder().addStroke(moveStroke).build())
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
        private const val HOLD_MS = 60L

        @Volatile
        var instance: BotAccessibilityService? = null
            private set

        val isRunning: Boolean get() = instance != null
    }
}
