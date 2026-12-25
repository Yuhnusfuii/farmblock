package com.farmblock.bot.solver

import com.farmblock.bot.solver.BlockColor.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlansTest {
    private val solver = PuzzleSolver(improveMs = 300)

    private fun replay(board: BoardState, moves: List<Move>): BoardState = moves.fold(board) { b, m ->
        assertTrue("Illegal $m on\n${b.toAscii()}", solver.isLegal(b, m))
        b.apply(m)
    }

    @Test
    fun canPlayAgreesWithSolverAlongLevel9() {
        var b = SampleLevels.level9()
        for (m in solver.solve(b).moves) {
            val legal = solver.legalMoves(b).toSet()
            for (block in b.blocks) for (e in Edge.entries) {
                val exit = Move(block.id, 0, 0, e)
                assertEquals("$exit", exit in legal, Plans.canPlay(b, exit))
                for (k in 1..3) Move(block.id, e.dr * k, e.dc * k).let { assertEquals("$it", it in legal, Plans.canPlay(b, it)) }
            }
            b = b.apply(m)
        }
    }

    @Test
    fun movesOfOneBlockAreGrouped() {
        // the red block's two moves are separated by an unrelated blue one
        val board = BoardState(
            4, 4, listOf(Block(1, RED, listOf(Cell(0, 0))), Block(2, BLUE, listOf(Cell(3, 3)))),
            listOf(Gate(Edge.RIGHT, 2, 1, RED), Gate(Edge.TOP, 3, 1, BLUE)),
        )
        val plan = listOf(Move(1, 2, 0), Move(2, 0, -1), Move(1, 0, 0, Edge.RIGHT), Move(2, 0, 1), Move(2, 0, 0, Edge.TOP))
        val grouped = Plans.groupByBlock(board, plan)
        assertTrue(replay(board, grouped).isSolved)
        assertEquals(4, Plans.strokes(plan))
        assertEquals(grouped.toString(), 2, Plans.strokes(grouped))
    }

    @Test
    fun groupingKeepsLevel9Solved() {
        val board = SampleLevels.level9()
        val moves = solver.solve(board).moves
        val again = Plans.groupByBlock(board, moves)
        assertTrue(replay(board, again).isSolved)
        assertTrue(Plans.strokes(again) <= Plans.strokes(moves))
    }

    /** Every drag of the plan stops one cell short or doesn't stop where it should: the plan must go on. */
    @Test
    fun planIsResumedAfterAnInaccurateDrag() {
        val board = SampleLevels.level9()
        val plan = solver.solve(board).moves
        var b = board
        for ((k, m) in plan.withIndex()) {
            val wrong = if (m.isExit) null else listOf(Move(m.blockId, m.dr - Integer.signum(m.dr), m.dc - Integer.signum(m.dc)),
                Move(m.blockId, m.dr + Integer.signum(m.dr), m.dc + Integer.signum(m.dc))).firstOrNull { Plans.canPlay(b, it) }
            if (wrong != null) {
                val screen = b.apply(wrong)
                val r = Plans.resume(b, plan.drop(k)) { it.sameCellColorsAs(screen) }
                assertNotNull("$wrong instead of $m", r)
                assertEquals(screen, r!!.state)
                assertTrue(replay(screen, r.moves).isSolved)
                assertTrue(r.moves.size <= plan.size - k + 2)
            }
            b = b.apply(m)
        }
    }

    @Test
    fun fewestDragsGivesLegalAndShorterPlans() {
        val board = SampleLevels.level9()
        val plan = PuzzleSolver(fewestDrags = true).solve(board)
        assertTrue(replay(board, plan.moves).isSolved)
        val usual = solver.solve(board).moves
        assertTrue("${Plans.strokes(plan.moves)} vs ${Plans.strokes(usual)}", Plans.strokes(plan.moves) < Plans.strokes(usual))
    }

    @Test
    fun hopelessBoardIsNotResumed() {
        val board = SampleLevels.level9()
        assertNull(Plans.resume(board, solver.solve(board).moves) { false })
    }
}
