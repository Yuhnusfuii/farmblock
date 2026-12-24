package com.farmblock.bot.solver

import com.farmblock.bot.solver.AxisConstraint.HORIZONTAL
import com.farmblock.bot.solver.BlockColor.*

/** Hand-encoded reference levels (see docs/reference_level9.jpg). */
object SampleLevels {

    private fun rect(r0: Int, c0: Int, h: Int, w: Int): List<Cell> =
        (r0 until r0 + h).flatMap { r -> (c0 until c0 + w).map { c -> Cell(r, c) } }

    /**
     * "Cấp độ 9" – the playable grid in the screenshot is 7 columns x 8 rows.
     *
     * ```
     *      c0 c1 c2 c3 c4 c5 c6        gates:
     *  r0   B  B  .  P  .  R  R        TOP    cols 2-4 RED
     *  r1   B  B  P  P  P  R  R        LEFT   rows 0-1 PINK, rows 3-4 YELLOW, rows 6-7 CYAN
     *  r2   G  .  #  #  #  .  C        RIGHT  rows 0-1 PINK, rows 3-4 BLUE,   rows 6-7 ORANGE
     *  r3   G  .  .  G  .  .  C        BOTTOM cols 2-4 DARK_GREEN
     *  r4   R  .  .  G  .  .  G
     *  r5   R  .  #  #  #  .  G        # = stone (fixed)
     *  r6   B  B  O  O  O  Y  Y        O = orange <->, row 7 cyan <->
     *  r7   B  B  C  C  C  Y  Y
     * ```
     */
    fun level9(): BoardState = BoardState(
        rows = 8,
        cols = 7,
        blocks = listOf(
            Block(1, BLUE, rect(0, 0, 2, 2)),
            Block(2, PINK, listOf(Cell(0, 3), Cell(1, 2), Cell(1, 3), Cell(1, 4))),
            Block(3, RED, rect(0, 5, 2, 2)),
            Block(4, DARK_GREEN, rect(2, 0, 2, 1)),
            Block(5, GRAY_STONE, rect(2, 2, 1, 3), isFixed = true),
            Block(6, CYAN, rect(2, 6, 2, 1)),
            Block(7, DARK_GREEN, rect(3, 3, 2, 1)),
            Block(8, RED, rect(4, 0, 2, 1)),
            Block(9, DARK_GREEN, rect(4, 6, 2, 1)),
            Block(10, GRAY_STONE, rect(5, 2, 1, 3), isFixed = true),
            Block(11, BLUE, rect(6, 0, 2, 2)),
            Block(12, ORANGE, rect(6, 2, 1, 3), HORIZONTAL),
            Block(13, YELLOW, rect(6, 5, 2, 2)),
            Block(14, CYAN, rect(7, 2, 1, 3), HORIZONTAL),
        ),
        gates = listOf(
            Gate(Edge.TOP, 2, 3, RED),
            Gate(Edge.LEFT, 0, 2, PINK),
            Gate(Edge.LEFT, 3, 2, YELLOW),
            Gate(Edge.LEFT, 6, 2, CYAN),
            Gate(Edge.RIGHT, 0, 2, PINK),
            Gate(Edge.RIGHT, 3, 2, BLUE),
            Gate(Edge.RIGHT, 6, 2, ORANGE),
            Gate(Edge.BOTTOM, 2, 3, DARK_GREEN),
        ),
    )
}
