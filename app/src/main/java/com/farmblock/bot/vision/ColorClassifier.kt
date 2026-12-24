package com.farmblock.bot.vision

import com.farmblock.bot.solver.BlockColor

/**
 * HSV heuristics tuned on Farm Block / Color Block Jam art (see docs/reference_level9.jpg).
 * Returns null for pixels that carry no reliable color information (outlines, white icons, grass).
 */
object ColorClassifier {

    fun classify(argb: Int): BlockColor? = classify(Hsv.of(argb))

    fun classify(c: Hsv): BlockColor? {
        val h = c.h
        val s = c.s
        val v = c.v
        if (v < 0.20f) return null                       // outlines / deep shadow
        if (s < 0.15f) return if (v in 0.35f..0.85f) BlockColor.GRAY_STONE else null // white icons, gray
        if (s < 0.47f && h in 185f..250f && v in 0.35f..0.92f) return BlockColor.GRAY_STONE // blue-gray studs
        if (s < 0.30f) return null
        return when {
            h < 12f || h >= 345f -> if (s > 0.45f) BlockColor.RED else null
            h < 34f -> if (v >= 0.76f && s >= 0.55f) BlockColor.ORANGE else BlockColor.EMPTY_BROWN
            h < 70f -> if (v >= 0.6f && s >= 0.45f) BlockColor.YELLOW else null
            h < 100f -> null                                // grass
            h < 152f -> BlockColor.DARK_GREEN
            h < 195f -> BlockColor.CYAN
            h < 255f -> BlockColor.BLUE
            h < 285f -> BlockColor.PURPLE
            else -> BlockColor.PINK
        }
    }

    /** Grass background of the game screen (olive green). */
    fun isGrass(argb: Int): Boolean {
        val c = Hsv.of(argb)
        return c.h in 50f..100f && c.s > 0.22f && c.v < 0.72f
    }

    /** White-ish arrow icon pixels. */
    fun isWhiteIcon(argb: Int): Boolean {
        val c = Hsv.of(argb)
        return c.s < 0.40f && c.v > 0.88f
    }
}
