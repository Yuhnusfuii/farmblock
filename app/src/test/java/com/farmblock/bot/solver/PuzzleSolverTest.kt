package com.farmblock.bot.solver

import com.farmblock.bot.solver.BlockColor.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PuzzleSolverTest {

    private val solver = PuzzleSolver()

    private fun rect(r0: Int, c0: Int, h: Int, w: Int) =
        (r0 until r0 + h).flatMap { r -> (c0 until c0 + w).map { c -> Cell(r, c) } }

    /** Replays [moves] verifying each is legal, and returns the final board. */
    private fun replay(board: BoardState, moves: List<Move>): BoardState {
        var b = board
        for (m in moves) {
            assertTrue("Illegal move $m on\n${b.toAscii()}", solver.isLegal(b, m))
            b = b.apply(m)
        }
        return b
    }

    private fun assertSolves(board: BoardState, expectedMoves: Int? = null): PuzzleSolver.Result {
        val res = solver.solve(board)
        assertTrue("Not solved: ${res.message}", res.solved)
        assertTrue(replay(board, res.moves).isSolved)
        if (expectedMoves != null) assertEquals(res.moves.toString(), expectedMoves, res.moves.size)
        return res
    }

    @Test
    fun singleBlockExitsDirectly() {
        val board = BoardState(3, 3, listOf(Block(1, RED, listOf(Cell(1, 1)))), listOf(Gate(Edge.RIGHT, 1, 1, RED)))
        val res = assertSolves(board, 1)
        assertEquals(Move(1, 0, 0, Edge.RIGHT), res.moves.single())
    }

    @Test
    fun singleBlockSlidesThenExits() {
        // Gate on top at column 2, block at column 0 -> must slide right first.
        val board = BoardState(3, 3, listOf(Block(1, BLUE, listOf(Cell(2, 0)))), listOf(Gate(Edge.TOP, 2, 1, BLUE)))
        val res = assertSolves(board, 2)
        assertEquals(Move(1, 0, 2), res.moves[0])
        assertEquals(Move(1, 0, 0, Edge.TOP), res.moves[1])
    }

    @Test
    fun colorMismatchCannotExit() {
        val board = BoardState(3, 3, listOf(Block(1, RED, listOf(Cell(1, 1)))), listOf(Gate(Edge.RIGHT, 0, 3, BLUE)))
        assertFalse(solver.solve(board).solved)
        assertTrue(solver.legalMoves(board).none { it.isExit })
    }

    @Test
    fun blockWiderThanGateCannotExit() {
        val board = BoardState(4, 4, listOf(Block(1, RED, rect(1, 1, 1, 2))), listOf(Gate(Edge.TOP, 1, 1, RED)))
        assertFalse(solver.solve(board).solved)
    }

    @Test
    fun multiBlockExits() {
        val board = BoardState(
            4, 4,
            listOf(
                Block(1, RED, rect(0, 0, 1, 2)),
                Block(2, BLUE, rect(2, 2, 2, 1)),
                Block(3, YELLOW, listOf(Cell(3, 0))),
            ),
            listOf(Gate(Edge.TOP, 0, 2, RED), Gate(Edge.RIGHT, 2, 2, BLUE), Gate(Edge.BOTTOM, 0, 1, YELLOW)),
        )
        assertSolves(board, 3)
    }

    @Test
    fun blockedPathRequiresClearingFirst() {
        // Red at (1,0) wants to exit RIGHT through row 1, but blue sits at (1,2) and must leave via TOP first.
        val board = BoardState(
            3, 3,
            listOf(Block(1, RED, listOf(Cell(1, 0))), Block(2, BLUE, listOf(Cell(1, 2)))),
            listOf(Gate(Edge.RIGHT, 1, 1, RED), Gate(Edge.TOP, 2, 1, BLUE)),
        )
        assertTrue(solver.legalMoves(board).none { it.blockId == 1 && it.isExit })
        val res = assertSolves(board, 2)
        assertEquals(2, res.moves[0].blockId)
    }

    @Test
    fun directionalHorizontalBlockCannotMoveVertically() {
        val horiz = Block(1, ORANGE, rect(1, 0, 1, 2), AxisConstraint.HORIZONTAL)
        val board = BoardState(3, 4, listOf(horiz), listOf(Gate(Edge.TOP, 0, 2, ORANGE)))
        assertTrue(solver.legalMoves(board).all { it.dr == 0 && (it.exitEdge == null || !it.exitEdge.isHorizontalEdge) })
        assertFalse("<-> block must not exit through a TOP gate", solver.solve(board).solved)

        val board2 = board.copy(gates = listOf(Gate(Edge.RIGHT, 1, 1, ORANGE)))
        assertSolves(board2, 1)
    }

    @Test
    fun verticalConstraintAllowsOnlyUpDown() {
        val b = Block(1, CYAN, listOf(Cell(1, 1)), AxisConstraint.VERTICAL)
        val board = BoardState(3, 3, listOf(b), listOf(Gate(Edge.BOTTOM, 1, 1, CYAN)))
        assertTrue(solver.legalMoves(board).all { it.dc == 0 })
        assertSolves(board, 1)
    }

    @Test
    fun fixedStoneNeverMovesAndBlocks() {
        // A full-width stone wall separates the red block from the only (top) red gate -> unsolvable.
        val wall = BoardState(
            3, 3,
            listOf(Block(1, RED, listOf(Cell(2, 1))), Block(2, GRAY_STONE, rect(1, 0, 1, 3), isFixed = true)),
            listOf(Gate(Edge.TOP, 1, 1, RED)),
        )
        assertTrue(solver.legalMoves(wall).none { it.blockId == 2 })
        assertFalse(solver.solve(wall).solved)

        // A single stone above the red block: it must walk around it (left, up 2, right, exit).
        val single = BoardState(
            3, 3,
            listOf(Block(1, RED, listOf(Cell(2, 1))), Block(2, GRAY_STONE, listOf(Cell(1, 1)), isFixed = true)),
            listOf(Gate(Edge.TOP, 1, 1, RED)),
        )
        val res = assertSolves(single, 4)
        assertTrue(res.moves.none { it.blockId == 2 })
    }

    @Test
    fun lShapedBlockExitsWhenFullyInsideGate() {
        // L shape:  X.
        //           XX
        val l = Block(1, PURPLE, listOf(Cell(0, 0), Cell(1, 0), Cell(1, 1)))
        val board = BoardState(4, 4, listOf(l), listOf(Gate(Edge.BOTTOM, 2, 2, PURPLE)))
        assertSolves(board, 2) // slide right 2, then exit bottom
    }

    @Test
    fun tShapedBlockNavigatesAroundObstacle() {
        val t = Block(1, PINK, listOf(Cell(0, 1), Cell(1, 0), Cell(1, 1), Cell(1, 2)))
        val stone = Block(2, GRAY_STONE, listOf(Cell(3, 0)), isFixed = true)
        val board = BoardState(4, 4, listOf(t, stone), listOf(Gate(Edge.LEFT, 0, 2, PINK)))
        assertSolves(board, 1)
        // Gate on RIGHT rows 2-3: sliding straight down 2 would overlap the stone at (3,0),
        // so the T must go right 1, down 2, then exit -> 3 moves.
        val board2 = board.copy(gates = listOf(Gate(Edge.RIGHT, 2, 2, PINK)))
        assertSolves(board2, 3)
    }

    @Test
    fun identicalBlocksAreSolvedWithCanonicalHashing() {
        val board = BoardState(
            4, 4,
            listOf(Block(1, RED, listOf(Cell(3, 0))), Block(2, RED, listOf(Cell(3, 3))), Block(3, RED, listOf(Cell(0, 0)))),
            listOf(Gate(Edge.TOP, 1, 1, RED)),
        )
        assertSolves(board, 6)
    }

    @Test
    fun level9FromReferenceScreenshot() {
        val board = SampleLevels.level9()
        assertTrue(board.validate().toString(), board.validate().isEmpty())
        assertEquals(12, board.blocks.count { !it.isFixed })
        val res = assertSolves(board)
        println("Level 9 solved in ${res.moves.size} moves, ${res.statesExplored} states, ${res.timeMs} ms")
        res.moves.forEach { println("  $it") }
        // stones never move
        assertTrue(res.moves.none { it.blockId == 5 || it.blockId == 10 })
        // <-> blocks only move horizontally
        assertTrue(res.moves.filter { it.blockId == 12 || it.blockId == 14 }.all { it.dr == 0 })
    }

    @Test
    fun level9FirstSolutionIsFound() {
        // Phase 1 alone (no improvement time) must find a solution in a few thousand states. The old
        // optimal-first search burned 600k states first, which exceeded the 20 s timeout on phones.
        val res = PuzzleSolver(improveMs = 0).solve(SampleLevels.level9())
        assertTrue(res.message, res.solved)
        assertTrue("explored ${res.statesExplored} states", res.statesExplored < 50_000)
        assertTrue(replay(SampleLevels.level9(), res.moves).isSolved)
    }

    @Test
    fun level9ImprovementShortensTheFirstSolution() {
        val first = PuzzleSolver(improveMs = 0).solve(SampleLevels.level9())
        val improved = PuzzleSolver(improveMs = 60_000, improveBudget = 60_000).solve(SampleLevels.level9())
        assertTrue(improved.solved)
        assertTrue("${improved.moves.size} vs ${first.moves.size}", improved.moves.size < first.moves.size)
        assertTrue(replay(SampleLevels.level9(), improved.moves).isSolved)
    }

    @Test
    fun smallBoardsAreProvenOptimal() {
        val board = BoardState(3, 3, listOf(Block(1, BLUE, listOf(Cell(2, 0)))), listOf(Gate(Edge.TOP, 2, 1, BLUE)))
        val res = solver.solve(board)
        assertTrue(res.optimal)
        assertEquals(2, res.moves.size)
    }

    @Test
    fun misdetectedArrowIsRejectedImmediately() {
        // Level 9 with a bogus <-> on the 2x2 blue block (rows 6-7): the only blue gate is RIGHT rows 3-4,
        // so the block can never leave. This used to search for the full 20 s and report "Timeout".
        val board = SampleLevels.level9().let { b ->
            b.copy(blocks = b.blocks.map { if (it.id == 11) it.copy(constraint = AxisConstraint.HORIZONTAL) else it })
        }
        assertEquals(listOf(11), board.unexitableBlocks().map { it.id })
        val res = solver.solve(board)
        assertFalse(res.solved)
        assertEquals(0, res.statesExplored)
        assertTrue(res.message, res.message.contains("#11"))
    }

    @Test
    fun canEverExitRespectsAxisSizeAndColor() {
        val gates = listOf(Gate(Edge.RIGHT, 3, 2, BLUE), Gate(Edge.TOP, 0, 1, RED))
        fun board(b: Block) = BoardState(6, 6, listOf(b), gates)
        val free2x2 = Block(1, BLUE, rect(0, 0, 2, 2))
        assertTrue(board(free2x2).canEverExit(free2x2))
        val horizWrongRows = free2x2.copy(constraint = AxisConstraint.HORIZONTAL)
        assertFalse(board(horizWrongRows).canEverExit(horizWrongRows))
        val horizRightRows = Block(1, BLUE, rect(3, 0, 2, 2), AxisConstraint.HORIZONTAL)
        assertTrue(board(horizRightRows).canEverExit(horizRightRows))
        val vertical = Block(1, BLUE, rect(3, 0, 2, 1), AxisConstraint.VERTICAL)
        assertFalse(board(vertical).canEverExit(vertical)) // no TOP/BOTTOM blue gate
        val wideRed = Block(1, RED, rect(4, 0, 1, 2))
        assertFalse(board(wideRed).canEverExit(wideRed))   // 2 wide, red gate is 1 wide
        val green = Block(1, DARK_GREEN, listOf(Cell(0, 0)))
        assertFalse(board(green).canEverExit(green))       // no green gate
    }

    // ------------------------------------------------------------------ sameLayoutAs

    private val gates = listOf(Gate(Edge.RIGHT, 0, 2, RED))

    private fun layoutA() = BoardState(
        4, 4,
        listOf(
            Block(1, RED, rect(0, 0, 1, 2)),
            Block(2, BLUE, listOf(Cell(2, 2)), AxisConstraint.HORIZONTAL),
            Block(3, GRAY_STONE, listOf(Cell(3, 3)), isFixed = true),
        ),
        gates,
    )

    @Test
    fun sameLayoutIgnoresBlockIdsOrderAndCellOrder() {
        val renumbered = BoardState(
            4, 4,
            listOf(
                Block(7, GRAY_STONE, listOf(Cell(3, 3)), isFixed = true),
                Block(5, RED, rect(0, 0, 1, 2).reversed()),
                Block(9, BLUE, listOf(Cell(2, 2)), AxisConstraint.HORIZONTAL),
            ),
            emptyList(),
        )
        assertTrue(layoutA().sameLayoutAs(renumbered))
        assertTrue(renumbered.sameLayoutAs(layoutA()))
        assertTrue(layoutA().sameLayoutAs(layoutA()))
    }

    @Test
    fun sameLayoutDetectsMovedRemovedOrChangedBlocks() {
        val a = layoutA()
        assertFalse("moved", a.sameLayoutAs(a.apply(Move(2, 0, -1))))
        assertFalse("exited", a.sameLayoutAs(a.apply(Move(1, 0, 0, Edge.RIGHT))))
        assertFalse("color", a.sameLayoutAs(a.copy(blocks = a.blocks.map { if (it.id == 1) it.copy(color = YELLOW) else it })))
        assertFalse("constraint", a.sameLayoutAs(a.copy(blocks = a.blocks.map { if (it.id == 2) it.copy(constraint = AxisConstraint.FREE) else it })))
        assertFalse("fixed", a.sameLayoutAs(a.copy(blocks = a.blocks.map { if (it.id == 3) it.copy(isFixed = false) else it })))
        assertFalse("size", a.sameLayoutAs(a.copy(rows = 5)))
    }

    @Test
    fun sameLayoutMatchesExpectedStateAfterDetectorRenumbering() {
        // Simulates the bot's verification: plan a move, then compare with a re-detected board.
        val before = layoutA()
        val expected = before.apply(Move(2, 0, -2))
        val redetected = BoardState(
            4, 4,
            listOf(
                Block(1, BLUE, listOf(Cell(2, 0)), AxisConstraint.HORIZONTAL),
                Block(2, RED, rect(0, 0, 1, 2)),
                Block(3, GRAY_STONE, listOf(Cell(3, 3)), isFixed = true),
            ),
            gates,
        )
        assertTrue(redetected.sameLayoutAs(expected))
        assertFalse(redetected.sameLayoutAs(before))
    }

    @Test
    fun sameLayoutCountsDuplicateIdenticalBlocks() {
        val one = BoardState(3, 3, listOf(Block(1, RED, listOf(Cell(0, 0)))), emptyList())
        val two = BoardState(3, 3, listOf(Block(1, RED, listOf(Cell(0, 0))), Block(2, RED, listOf(Cell(0, 0)))), emptyList())
        assertFalse(one.sameLayoutAs(two))
        assertTrue(two.sameLayoutAs(two.copy(blocks = two.blocks.reversed())))
    }

    @Test
    fun sameCellColorsIgnoresGroupingButSeesEveryMove() {
        val level = SampleLevels.level9()
        // 7 and 9 touching, then merged into one block as a misdetection would do
        val touching = level.apply(Move(7, 0, 2))
        val a = touching.block(7)!!
        val b = touching.block(9)!!
        val merged = touching.copy(blocks = touching.blocks.filter { it.id != 7 && it.id != 9 } + a.copy(cells = a.cells + b.cells))
        assertTrue(merged.sameCellColorsAs(touching))
        assertFalse(merged.sameLayoutAs(touching))
        for (m in solver.legalMoves(touching)) assertFalse("$m", touching.apply(m).sameCellColorsAs(touching))
    }

    @Test
    fun level9SolutionIsShort() {
        val res = PuzzleSolver(improveMs = 15_000, timeoutMs = 30_000).solve(SampleLevels.level9())
        assertTrue("${res.moves.size} moves", res.solved && res.moves.size <= 42)
    }

    // ---------------------------------------------------------------- two-layer blocks

    @Test
    fun outerLayerExitsFirstThenInner() {
        val b = Block(1, RED, listOf(Cell(1, 1)), inner = BLUE)
        val board = BoardState(3, 4, listOf(b), listOf(Gate(Edge.RIGHT, 1, 1, RED), Gate(Edge.LEFT, 1, 1, BLUE)))
        // the inner block stays on the board, touching the gate the outer layer left through
        val peeled = board.apply(Move(1, 0, 0, Edge.RIGHT))
        assertEquals(listOf(Block(1, BLUE, listOf(Cell(1, 3)))), peeled.blocks)
        assertFalse("inner color must not exit before the outer layer", solver.isLegal(board, Move(1, 0, 0, Edge.LEFT)))
        val res = assertSolves(board, 2)
        assertEquals(listOf(Edge.RIGHT, Edge.LEFT), res.moves.map { it.exitEdge })
    }

    @Test
    fun innerLayerWithoutGateIsReported() {
        val b = Block(1, RED, listOf(Cell(1, 1)), inner = BLUE)
        val res = solver.solve(BoardState(3, 3, listOf(b), listOf(Gate(Edge.RIGHT, 1, 1, RED))))
        assertFalse(res.solved)
        assertTrue(res.message, res.message.startsWith("No gate reachable") && "inner Blue" in res.message)
    }

    /** Random small boards with layered blocks: same optimum as a plain BFS that uses only the public rules. */
    @Test
    fun layeredBoardsMatchBruteForce() {
        val rnd = java.util.Random(7)
        val colors = listOf(RED, BLUE, YELLOW)
        val shapes = listOf(rect(0, 0, 1, 1), rect(0, 0, 1, 2), rect(0, 0, 2, 1))
        var solvable = 0
        repeat(150) {
            val used = HashSet<Cell>()
            val blocks = ArrayList<Block>()
            for (id in 1..4) {
                val shape = shapes[rnd.nextInt(shapes.size)]
                val dr = rnd.nextInt(3)
                val dc = rnd.nextInt(3)
                val cells = shape.map { Cell(it.r + dr, it.c + dc) }
                if (cells.any { it.r > 2 || it.c > 2 || it in used }) continue
                used += cells
                if (id == 4) { blocks += Block(id, GRAY_STONE, cells, isFixed = true); continue }
                val color = colors[rnd.nextInt(3)]
                blocks += Block(id, color, cells, inner = if (rnd.nextInt(3) > 0) (colors - color)[rnd.nextInt(2)] else null)
            }
            val edges = Edge.entries.shuffled(rnd)
            val gates = colors.mapIndexed { i, c -> Gate(edges[i], rnd.nextInt(2), 2, c) }
            val board = BoardState(3, 3, blocks, gates)
            if (board.isSolved) return@repeat

            var layer = setOf(board)
            val seen = HashSet(layer)
            var depth = 0
            while (layer.isNotEmpty() && layer.none { it.isSolved }) {
                depth++
                layer = layer.flatMap { b -> solver.legalMoves(b).map { b.apply(it) } }.filter { seen.add(it) }.toSet()
            }
            val res = solver.solve(board)
            assertEquals(board.toString(), layer.isNotEmpty(), res.solved)
            if (res.solved) {
                solvable++
                assertTrue(replay(board, res.moves).isSolved)
                assertTrue(res.optimal)
                assertEquals(board.toString(), depth, res.moves.size)
            }
        }
        assertTrue("only $solvable solvable boards", solvable >= 30)
    }
}
