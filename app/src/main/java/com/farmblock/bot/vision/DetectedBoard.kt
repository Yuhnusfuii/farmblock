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
) {
    fun cellCenterX(c: Double): Float = (gridRect.left + c * cellWidth).toFloat()
    fun cellCenterY(r: Double): Float = (gridRect.top + r * cellHeight).toFloat()

    /** Screen-space center of a block (in its current position). */
    fun blockCenter(block: Block): Pair<Float, Float> =
        cellCenterX(block.centerC) to cellCenterY(block.centerR)

    /**
     * Point to touch when dragging a block: center of the block cell closest to its centroid
     * (the centroid of an L/T/U shape may lie outside the block).
     */
    fun grabPoint(block: Block): Pair<Float, Float> {
        val cell = block.cells.minBy {
            val dr = it.r + 0.5 - block.centerR
            val dc = it.c + 0.5 - block.centerC
            dr * dr + dc * dc
        }
        return cellCenterX(cell.c + 0.5) to cellCenterY(cell.r + 0.5)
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
        val (x, y) = grabPoint(block)
        val line = boardState.exitLine(block, edge)
        return when (edge) {
            Edge.TOP -> x to gridRect.top + line * cellHeight - overshootCells * cellHeight
            Edge.BOTTOM -> x to gridRect.top + (line + 1) * cellHeight + overshootCells * cellHeight
            Edge.LEFT -> gridRect.left + line * cellWidth - overshootCells * cellWidth to y
            Edge.RIGHT -> gridRect.left + (line + 1) * cellWidth + overshootCells * cellWidth to y
        }
    }
}
