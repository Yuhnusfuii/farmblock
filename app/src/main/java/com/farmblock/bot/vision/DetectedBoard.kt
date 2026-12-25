package com.farmblock.bot.vision

import com.farmblock.bot.solver.Block
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.BlockColor
import com.farmblock.bot.solver.Edge
import com.farmblock.bot.solver.Move

/** Simple float rectangle in screen pixels (kept platform-independent). */
data class BoardRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/**
 * Result of [BoardDetector.detect].
 * @param boardRect outer wooden board including its border (and gates)
 * @param gridRect  inner playable grid; cell (r, c) spans gridRect.left + c*cellWidth ...
 * @param cellColors raw per-cell classification, useful for debugging
 */
data class DetectedBoard(
    val boardRect: BoardRect,
    val gridRect: BoardRect,
    val cellWidth: Float,
    val cellHeight: Float,
    val boardState: BoardState,
    val confidence: Float,
    val cellColors: List<List<BlockColor>> = emptyList(),
    val warnings: List<String> = emptyList(),
    /** How much the board widens per pixel towards the bottom, relative to its width (perspective). */
    val widening: Float = 0f,
) {
    private fun scale(y: Float) = 1 + widening * (y - (boardRect.top + BoardDetector.EDGE_PIVOT * boardRect.height))

    /**
     * Where the point (r, c) of the board really is on the screen. The board is a tilted plane: lower rows are
     * wider and taller. On the uniform grid drags ended up to 0.3 cell off, so blocks jammed at corners.
     */
    fun toScreen(r: Double, c: Double): Pair<Float, Float> {
        val growth = scale(gridRect.bottom) / scale(gridRect.top)
        val t = (r / boardState.rows).toFloat()
        val y = gridRect.top + gridRect.height * t / (growth - (growth - 1) * t)
        return columnX(c.toFloat(), y) to y
    }

    /** Screen x of grid column [c] at height [y]. */
    fun columnX(c: Float, y: Float): Float = boardRect.centerX + (gridRect.left + c * cellWidth - boardRect.centerX) * scale(y)

    /**
     * Point to touch when dragging a block: center of the block cell closest to its centroid
     * (the centroid of an L/T/U shape may lie outside the block).
     */
    fun grabPoint(block: Block): Pair<Float, Float> = grabCell(block).let { toScreen(it.r + 0.5, it.c + 0.5) }

    private fun grabCell(block: Block) = block.cells.minBy {
        val dr = it.r + 0.5 - block.centerR
        val dc = it.c + 0.5 - block.centerC
        dr * dr + dc * dc
    }

    /** Points of a single drag that plays [moves], all of which move [block] (now at its first position). */
    fun dragPath(block: Block, moves: List<Move>): List<Pair<Float, Float>> {
        val points = mutableListOf(grabPoint(block))
        var b = block
        for (m in moves) {
            b = b.translated(m.dr, m.dc)
            points += if (m.exitEdge != null) exitPoint(b, m.exitEdge) else grabPoint(b)
        }
        return points
    }

    /** Screen point just beyond the gate the block uses on [edge], aligned with its grab point, for exit drags. */
    fun exitPoint(block: Block, edge: Edge, overshootCells: Float = 1.5f): Pair<Float, Float> {
        val cell = grabCell(block)
        val line = boardState.exitLine(block, edge)
        return when (edge) {
            Edge.TOP -> toScreen(line - overshootCells.toDouble(), cell.c + 0.5)
            Edge.BOTTOM -> toScreen(line + 1.0 + overshootCells, cell.c + 0.5)
            Edge.LEFT -> toScreen(cell.r + 0.5, line - overshootCells.toDouble())
            Edge.RIGHT -> toScreen(cell.r + 0.5, line + 1.0 + overshootCells)
        }
    }
}
