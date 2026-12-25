package com.farmblock.bot.solver

/** Cheap work on existing plans, so the bot doesn't have to solve again while a level's clock is running. */
object Plans {
    /** A board that is known to be on the screen and the moves that solve it. */
    class Resumed(val state: BoardState, val moves: List<Move>)

    /** Same rules as [PuzzleSolver.isLegal], but fast enough to check whole plans. */
    fun canPlay(board: BoardState, move: Move): Boolean {
        val block = board.block(move.blockId) ?: return false
        if (block.isFixed) return false
        val taken = HashSet<Cell>()
        for (b in board.blocks) if (b.id != block.id) taken += b.cells
        fun free(c: Cell) = board.inBounds(c) && c !in taken
        val edge = move.exitEdge
        if (edge != null) return block.constraint.allows(edge.dr, edge.dc) && board.gates.any { g ->
            g.edge == edge && g.color == block.color && block.cells.all { start ->
                var c = start
                var ok = g.covers(if (edge.isHorizontalEdge) c.c else c.r) && g.isInside(c.r, c.c, board.rows, board.cols)
                while (ok) {
                    c = Cell(c.r + edge.dr, c.c + edge.dc)
                    if (!g.isInside(c.r, c.c, board.rows, board.cols)) break
                    ok = free(c)
                }
                ok
            }
        }
        val length = maxOf(kotlin.math.abs(move.dr), kotlin.math.abs(move.dc))
        val dr = Integer.signum(move.dr)
        val dc = Integer.signum(move.dc)
        return length > 0 && (dr == 0 || dc == 0) && block.constraint.allows(dr, dc) &&
            (1..length).all { k -> block.cells.all { free(Cell(it.r + dr * k, it.c + dc * k)) } }
    }

    /** The fewest slides that bring block [id] to where it is ([dr], [dc]) cells from here, or null. */
    fun route(board: BoardState, id: Int, dr: Int, dc: Int): List<Move>? {
        val start = board.block(id) ?: return null
        val others = board.blocks.filter { it.id != id }.flatMapTo(HashSet()) { it.cells }
        val paths = LinkedHashMap<Cell, List<Move>>()
        paths[Cell(0, 0)] = emptyList()
        val queue = ArrayDeque(listOf(Cell(0, 0)))
        while (queue.isNotEmpty()) {
            val at = queue.removeFirst()
            val path = paths.getValue(at)
            if (at.r == dr && at.c == dc) return path
            for (e in Edge.entries) {
                if (!start.constraint.allows(e.dr, e.dc)) continue
                var k = 1
                while (start.cells.all { Cell(it.r + at.r + e.dr * k, it.c + at.c + e.dc * k).let { c -> board.inBounds(c) && c !in others } }) {
                    val to = Cell(at.r + e.dr * k, at.c + e.dc * k)
                    if (to !in paths) { paths[to] = path + Move(id, e.dr * k, e.dc * k); queue += to }
                    k++
                }
            }
        }
        return null
    }

    /** How many leading [moves] belong to the same block and can be played as one drag (an exit ends it). */
    fun strokeLength(moves: List<Move>): Int {
        var n = 0
        while (n < moves.size && moves[n].blockId == moves[0].blockId) if (moves[n++].isExit) break
        return n
    }

    fun strokes(moves: List<Move>): Int {
        var from = 0
        var count = 0
        while (from < moves.size) { from += strokeLength(moves.subList(from, moves.size)); count++ }
        return count
    }

    /**
     * Reorders [moves] so that moves of the same block follow each other where that is legal: they are then
     * played as one drag. The moves in between only change places, so the result still solves the board.
     */
    fun groupByBlock(board: BoardState, moves: List<Move>): List<Move> {
        val out = moves.toMutableList()
        var i = 0
        var state = board
        while (i < out.size) {
            val j = if (out[i].isExit) -1 else (i + 1 until out.size).firstOrNull { out[it].blockId == out[i].blockId } ?: -1
            if (j > i + 1) {
                val between = out.subList(i + 1, j).toList()
                val sameBlockAsBefore = i > 0 && out[i - 1].blockId == out[i].blockId && !out[i - 1].isExit
                val earlier = listOf(out[i], out[j]) + between
                val later = between + listOf(out[i], out[j])
                val better = when {
                    legalFrom(state, earlier) -> earlier
                    !sameBlockAsBefore && legalFrom(state, later) -> later
                    else -> null
                }
                if (better != null && strokes(out.take(i) + better + out.drop(j + 1)) < strokes(out)) {
                    for (k in better.indices) out[i + k] = better[k]
                    continue // the number of drags fell, so this ends
                }
            }
            state = state.apply(out[i])
            i++
        }
        return out
    }

    private fun legalFrom(board: BoardState, moves: List<Move>): Boolean {
        var b = board
        for (m in moves) {
            if (!canPlay(b, m)) return false
            b = b.apply(m)
        }
        return true
    }

    /**
     * Picks up a plan again after a drag did something else than planned (usually the block stopped a cell
     * short or went out by itself). [before] is the board before the drag, [plan] the moves from there, and
     * [isOnScreen] tells whether a board looks like the screen. First finds what happened (at most two moves
     * away from [before]), then the shortest way back to any later board of the plan (again at most two moves).
     * Returns null when the plan can't be saved that cheaply.
     */
    fun resume(before: BoardState, plan: List<Move>, isOnScreen: (BoardState) -> Boolean): Resumed? {
        val now = nearby(before).firstOrNull { isOnScreen(it.first) }?.first ?: return null
        val step = HashMap<BoardState, Int>()
        var b = before
        step[b] = 0
        plan.forEachIndexed { k, m -> b = b.apply(m); step[b] = k + 1 }
        return nearby(now).mapNotNull { (state, path) -> step[state]?.let { path + plan.drop(it) } }
            .minByOrNull { strokes(it) }
            ?.let { Resumed(now, it) }
    }

    /** Boards at most two moves away from [board] with the moves leading there, nearest first. */
    private fun nearby(board: BoardState): List<Pair<BoardState, List<Move>>> {
        val seen = LinkedHashMap<BoardState, List<Move>>()
        seen[board] = emptyList()
        repeat(2) {
            for ((state, path) in seen.entries.map { it.key to it.value }) {
                if (path.size != it) continue
                for (m in moves(state)) seen.getOrPut(state.apply(m)) { path + m }
            }
        }
        return seen.map { it.key to it.value }
    }

    private fun moves(board: BoardState): List<Move> = board.blocks.filter { !it.isFixed }.flatMap { b ->
        Edge.entries.flatMap { e ->
            val slides = generateSequence(1) { it + 1 }.map { Move(b.id, e.dr * it, e.dc * it) }.takeWhile { canPlay(board, it) }.toList()
            val exit = Move(b.id, 0, 0, e)
            if (canPlay(board, exit)) slides + exit else slides
        }
    }
}
