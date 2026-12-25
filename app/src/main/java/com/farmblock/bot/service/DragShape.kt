package com.farmblock.bot.service

import kotlin.math.hypot
import kotlin.math.max

/** The exact line a finger follows for one drag, at constant speed over [durationMs]. Pure Kotlin for tests. */
class DragShape(val line: List<Pair<Float, Float>>, val durationMs: Long) {
    companion object {
        private const val PX_PER_MS = 1.5
        private const val CORNER_WIGGLE_PX = 4f
        private const val CORNER_WIGGLES = 15 // 120 px of path ≈ 80 ms
        private const val MIN_DRAG_MS = 250L
        private const val MAX_DRAG_MS = 1100L

        /**
         * Straight legs between [points], stretched in time so the finger never outruns the game's touch
         * tracking ([PX_PER_MS]); never faster than [wantedMs]. At corners the finger lingers (tiny moves back
         * and forth): a block that lags behind must reach the corner before the finger turns, or it runs into
         * what it should go around.
         */
        fun of(points: List<Pair<Float, Float>>, wantedMs: Long, width: Float, height: Float): DragShape {
            val pts = points.mapIndexed { i, (x, y) -> if (i == 0) x to y else x.coerceIn(1f, width - 1f) to y.coerceIn(1f, height - 1f) }
            val line = mutableListOf(pts[0])
            for (k in 1 until pts.size) {
                val (ax, ay) = pts[k - 1]
                val (bx, by) = pts[k]
                val steps = 12 // intermediate points → smooth motion with plenty of MOVE events
                for (i in 1..steps) line += ax + (bx - ax) * i / steps to ay + (by - ay) * i / steps
                if (k < pts.lastIndex) repeat(CORNER_WIGGLES) {
                    line += bx - CORNER_WIGGLE_PX to by
                    line += bx to by
                }
            }
            val length = line.zipWithNext().sumOf { (a, b) -> hypot(b.first - a.first, b.second - a.second).toDouble() }
            val travelMs = (length / PX_PER_MS).toLong()
            val longest = if (pts.size > 2) max(MAX_DRAG_MS, travelMs) else MAX_DRAG_MS
            return DragShape(line, max(wantedMs, travelMs).coerceIn(MIN_DRAG_MS, longest))
        }
    }
}
