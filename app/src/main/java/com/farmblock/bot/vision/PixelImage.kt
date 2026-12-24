package com.farmblock.bot.vision

/** Platform-independent ARGB image (so detection logic is unit-testable on the JVM). */
class PixelImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(pixels.size >= width * height) { "Pixel buffer too small" }
    }

    fun get(x: Int, y: Int): Int = pixels[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]

    companion object {
        fun fromBitmap(bitmap: android.graphics.Bitmap): PixelImage {
            val w = bitmap.width
            val h = bitmap.height
            val px = IntArray(w * h)
            val src = if (bitmap.config == android.graphics.Bitmap.Config.HARDWARE) {
                bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            } else bitmap
            src.getPixels(px, 0, w, 0, 0, w, h)
            return PixelImage(w, h, px)
        }
    }
}

/** Hue in degrees [0, 360), saturation and value in [0, 1]. */
data class Hsv(val h: Float, val s: Float, val v: Float) {
    companion object {
        fun of(argb: Int): Hsv {
            val r = (argb shr 16 and 0xFF) / 255f
            val g = (argb shr 8 and 0xFF) / 255f
            val b = (argb and 0xFF) / 255f
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val d = max - min
            val h = when {
                d == 0f -> 0f
                max == r -> 60f * (((g - b) / d) % 6f)
                max == g -> 60f * ((b - r) / d + 2f)
                else -> 60f * ((r - g) / d + 4f)
            }.let { if (it < 0) it + 360f else it }
            val s = if (max == 0f) 0f else d / max
            return Hsv(h, s, max)
        }
    }
}
