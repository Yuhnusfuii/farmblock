package com.farmblock.bot.solver

/**
 * Memory-compact A* solver.
 *
 * Rules:
 *  - A movable block slides 1..k cells in one direction allowed by its [AxisConstraint] as long as it
 *    stays inside the board and does not overlap another block. Fixed blocks (stones) never move.
 *  - A block exits through a [Gate] when the colors match, the gate's edge direction is allowed by the
 *    block's constraint, every cell of the block lies inside the gate's index range along that edge,
 *    and the straight path from each cell to the gate is free of other blocks. Gates can also be on the
 *    inner edges of a notched board ([Gate.line]).
 *  - A two-layer block ([Block.inner]) only loses its outer layer when it exits: a block of the same
 *    shape in the inner color appears, touching the gate's edge, and has to exit through its own gate.
 *  - Goal: every non-fixed block has exited.
 *
 * Search (anytime):
 *  - Phase 1 (fast): weighted A* (f = g + 5·h'; weight 3 took twice as long on level 24) with an informed, inadmissible heuristic h' that also
 *    counts blockers. Finds *a* solution in a few thousand states even on large levels.
 *  - Phase 2 (improve): beam searches of growing width, layered by move count, then a small plain A* on
 *    the admissible heuristic h = Σ (1 + slides to a matching gate, see [exitDistances]). All are bounded by the
 *    best solution so far (g + h ≥ best is pruned). On level 9 an 800-wide beam gives ~38-40 moves in
 *    under a second, where re-running weighted A* for 3 s only got to ~39-48.
 *  - Exit-first pruning: if any block can exit for good, that exit is the only successor. Removing a
 *    block never restricts the others, so completeness and optimality are preserved. This does NOT hold
 *    for stripping an outer layer (the inner block stays and may be in the way), so that is an ordinary
 *    successor.
 *  - Canonical state hashing: interchangeable blocks (same color, shape, constraint) are stored in
 *    sorted order, so permutations of identical blocks are the same state.
 *  - Boards with a block that can never reach a matching gate (wrong color/size/axis, usually a
 *    misdetection) are rejected immediately instead of searching until the timeout.
 *
 * (Earlier versions ran the optimal search first with a 600k-state budget; on a phone that alone took
 * longer than the 20 s timeout on level 9, so the bot reported "Timeout" on solvable boards.)
 */
class PuzzleSolver(
    private val maxStates: Int = 3_000_000,
    private val timeoutMs: Long = 20_000,
    /**
     * Wall-clock budget for phase 2 (improving the first solution) up to [LONG_SOLUTION] moves; longer ones
     * get proportionally more, because playing a needless move takes over a second.
     */
    private val improveMs: Long = 2_000,
    /** State budget for the phase-2 search that can prove optimality (only succeeds on small boards). */
    private val improveBudget: Int = 20_000,
    /** Look for the fewest drags (a drag can go around corners) instead of the fewest straight slides. */
    private val fewestDrags: Boolean = false,
) {
    data class Result(
        val solved: Boolean,
        val moves: List<Move>,
        val statesExplored: Int,
        val timeMs: Long,
        val message: String,
        val optimal: Boolean = false,
    )

    // ---------------------------------------------------------------- public helpers

    /** All legal moves of [board] (without exit-first pruning). */
    fun legalMoves(board: BoardState): List<Move> {
        val ctx = Context(board)
        val pos = ctx.initialPositions()
        val occ = ctx.occupancy(pos)
        val out = ArrayList<Move>()
        for (i in ctx.movable) {
            if (pos[i] < 0) continue
            for ((k, g) in ctx.gatesFor[i].withIndex()) if (ctx.canExit(i, pos[i], k, occ)) out += Move(ctx.blocks[i].id, 0, 0, g.edge)
            ctx.forEachSlide(i, pos[i], occ) { dr, dc -> out += Move(ctx.blocks[i].id, dr, dc) }
        }
        return out
    }

    fun isLegal(board: BoardState, move: Move): Boolean = legalMoves(board).contains(move)

    /** Returns the next move of an optimal/near-optimal solution, or null if unsolved. */
    fun nextMove(board: BoardState): Move? = solve(board).moves.firstOrNull()

    // ---------------------------------------------------------------- search

    /**
     * Solves [board]. [shouldStop] is polled regularly (e.g. coroutine cancellation); when it returns
     * true the search ends early with the best solution found so far, if any.
     */
    fun solve(board: BoardState, shouldStop: () -> Boolean = { false }): Result {
        val start = System.currentTimeMillis()
        val problems = board.validate()
        if (problems.isNotEmpty()) return Result(false, emptyList(), 0, 0, "Invalid board: " + problems.joinToString("; "))
        if (board.isSolved) return Result(true, emptyList(), 0, 0, "Already solved", optimal = true)

        val stuck = board.unexitableBlocks()
        if (stuck.isNotEmpty()) {
            val desc = stuck.joinToString { b ->
                val axis = when (b.constraint) {
                    AxisConstraint.HORIZONTAL -> " <->"
                    AxisConstraint.VERTICAL -> " ^v"
                    AxisConstraint.FREE -> ""
                }
                // say which layer is stuck: the outer color may be fine
                val outerOk = b.inner != null && board.canEverExit(b.copy(inner = null))
                val layer = if (outerOk) " (lớp trong / inner ${b.inner?.label})" else ""
                "#${b.id} ${b.color.label}$axis$layer"
            }
            return Result(false, emptyList(), 0, 0, "No gate reachable for block $desc")
        }

        val deadline = start + timeoutMs
        return if (board.hasIce) solveAroundIce(board, start, deadline, shouldStop)
        else run(board, Context(board), start, deadline, shouldStop)
    }

    /**
     * Frozen blocks ([BlockColor.ICE]) hide their color and thaw when other blocks leave, so what comes after
     * that can't be planned. The result is a plan that gets out every block that can leave while the ice is an
     * obstacle ([Result.solved] is true if that is at least one); the caller looks at the board again when the
     * ice breaks or the plan ends. This can't lead into a dead end: a missing block never restricts the others.
     */
    private fun solveAroundIce(board: BoardState, start: Long, deadline: Long, shouldStop: () -> Boolean): Result {
        val moves = ArrayList<Move>()
        var explored = 0
        var now = board
        fun play(plan: List<Move>) { moves += plan; now = plan.fold(now) { b, m -> b.apply(m) } }

        // Get out as many as possible quickly. The first ice usually breaks after a few exits and then
        // everything is planned again, so a long search for the best plan would be wasted (level 30: 20 s).
        val all = Context(now).exitable()
        if (all.isNotEmpty()) {
            val ctx = Context(now, all.toSet())
            for (width in ICE_BEAM_WIDTHS) {
                val limit = minOf(deadline, System.currentTimeMillis() + ICE_BEAM_MS)
                val r = dragBeam(now, ctx, width, NO_BOUND, limit, shouldStop, partial = true)
                explored += r.expanded
                if (r.moves != null) { play(r.moves); break }
            }
        }
        // the beam can miss some: try the rest one by one, briefly if there is already something to do
        val patience = if (moves.isEmpty()) deadline else minOf(deadline, System.currentTimeMillis() + ICE_EXTRA_MS)
        search@ while (System.currentTimeMillis() < patience && !shouldStop()) {
            for (target in Context(now).exitable()) {
                val limit = minOf(patience, System.currentTimeMillis() + ICE_ATTEMPT_MS)
                val r = search(Context(now, setOf(target)), 1, 5, true, maxStates, limit, shouldStop)
                explored += r.expanded
                if (r.moves == null) continue
                play(r.moves)
                continue@search
            }
            break
        }
        val ms = System.currentTimeMillis() - start
        return if (moves.isEmpty()) Result(false, moves, explored, ms, "Không khối nào ra được khi còn băng / No block can leave while others are frozen")
        else Result(true, compact(Plans.groupByBlock(board, compact(moves))), explored, ms, "Solved up to the ice")
    }

    /** Both search phases on [ctx], which knows the blocks that have to leave. */
    private fun run(board: BoardState, ctx: Context, start: Long, deadline: Long, shouldStop: () -> Boolean): Result {

        // ---- phase 1: fast weighted A*
        val first = search(ctx, gWeight = 1, hWeight = 5, informed = true, budget = maxStates, deadline = deadline, shouldStop = shouldStop)
        var expanded = first.expanded
        if (first.moves == null) {
            val ms = System.currentTimeMillis() - start
            return when {
                first.exhausted -> Result(false, emptyList(), expanded, ms, "No solution exists")
                shouldStop() -> Result(false, emptyList(), expanded, ms, "Stopped")
                System.currentTimeMillis() >= deadline -> Result(false, emptyList(), expanded, ms, "Timeout after ${timeoutMs}ms")
                else -> Result(false, emptyList(), expanded, ms, "State limit reached ($maxStates)")
            }
        }

        // ---- phase 2: improve, bounded by the best length found so far
        var best: List<Move> = first.moves
        var optimal = false
        val improveDeadline = minOf(deadline, System.currentTimeMillis() + improveMs * maxOf(best.size, LONG_SOLUTION) / LONG_SOLUTION)
        if (fewestDrags) {
            best = Plans.groupByBlock(board, compact(best))
            for (width in DRAG_BEAM_WIDTHS) {
                if (System.currentTimeMillis() >= improveDeadline || shouldStop()) break
                val r = dragBeam(board, ctx, width, bound = Plans.strokes(best), deadline = improveDeadline, shouldStop = shouldStop)
                expanded += r.expanded
                if (r.moves != null) best = r.moves
            }
            return Result(true, best, expanded, System.currentTimeMillis() - start, "Solved")
        }
        for (width in BEAM_WIDTHS) {
            if (System.currentTimeMillis() >= improveDeadline || shouldStop()) break
            val r = beam(ctx, width, bound = best.size, deadline = improveDeadline, shouldStop = shouldStop)
            expanded += r.expanded
            if (r.moves != null) best = r.moves
        }
        // Small boards: a bounded admissible A* finds the optimum or proves that `best` already is one.
        if (System.currentTimeMillis() < improveDeadline && !shouldStop()) {
            val r = search(
                ctx, gWeight = 1, hWeight = 1, informed = false, budget = improveBudget,
                deadline = improveDeadline, shouldStop = shouldStop, bound = best.size,
            )
            expanded += r.expanded
            if (r.moves != null) best = r.moves
            optimal = r.moves != null || r.exhausted
        }

        val ms = System.currentTimeMillis() - start
        return Result(true, compact(Plans.groupByBlock(board, compact(best))), expanded, ms, if (optimal) "Solved (optimal)" else "Solved", optimal = optimal)
    }

    /**
     * Merges consecutive slides of the same block along the same axis (e.g. DOWN 2 + DOWN 1 -> DOWN 3,
     * RIGHT 3 + LEFT 1 -> RIGHT 2). The merged slide sweeps a subset of cells that were already free.
     */
    fun compact(moves: List<Move>): List<Move> {
        val out = ArrayList<Move>()
        for (m in moves) {
            val last = out.lastOrNull()
            if (last != null && !last.isExit && !m.isExit && last.blockId == m.blockId &&
                ((last.dr == 0 && m.dr == 0) || (last.dc == 0 && m.dc == 0))
            ) {
                out.removeAt(out.size - 1)
                val merged = Move(m.blockId, last.dr + m.dr, last.dc + m.dc)
                if (merged.dr != 0 || merged.dc != 0) out += merged
            } else {
                out += m
            }
        }
        return out
    }

    private class SearchOutcome(val moves: List<Move>?, val expanded: Int, val exhausted: Boolean)

    /**
     * Best-first search with priority `gWeight·g + hWeight·h` (h informed or admissible). Successors whose
     * `g + h_admissible ≥ bound` are pruned, so with a finite [bound] only strictly shorter solutions are
     * returned and `exhausted` means none exists.
     */
    private fun search(
        ctx: Context,
        gWeight: Int,
        hWeight: Int,
        informed: Boolean,
        budget: Int,
        deadline: Long,
        shouldStop: () -> Boolean,
        bound: Int = Int.MAX_VALUE,
    ): SearchOutcome {
        val n = ctx.n
        val store = StateStore(n)
        val queue = BucketQueue()

        val init = ctx.initialPositions()
        ctx.canonicalize(init)
        if (ctx.h(init, informed = false) >= bound) return SearchOutcome(null, 0, exhausted = true)
        val root = store.insert(init, parent = -1, move = 0, g = 0)
        queue.push(hWeight * ctx.h(init, informed), root)

        var expanded = 0
        val pos = IntArray(n)
        while (true) {
            val node = queue.pop()
            if (node < 0) return SearchOutcome(null, expanded, exhausted = true)
            store.read(node, pos)
            val g = store.g(node)
            if (store.closed(node)) continue
            store.close(node)
            if (ctx.remaining(pos) == 0) return SearchOutcome(store.path(node, ctx), expanded, exhausted = false)
            if (++expanded >= budget) return SearchOutcome(null, expanded, exhausted = false)
            if ((expanded and 0x3FF) == 0 && (System.currentTimeMillis() > deadline || shouldStop())) {
                return SearchOutcome(null, expanded, exhausted = false)
            }

            val occ = ctx.occupancy(pos)
            val ng = g + 1

            fun push(blockIdx: Int, dr: Int, dc: Int, edgeOrd: Int) {
                val tmp = pos.copyOf()
                ctx.move(tmp, blockIdx, dr, dc, edgeOrd)
                ctx.canonicalize(tmp)
                val existing = store.find(tmp)
                if (existing >= 0 && store.g(existing) <= ng) return
                val hAdm = if (informed && bound == Int.MAX_VALUE) 0 else ctx.h(tmp, informed = false)
                if (bound != Int.MAX_VALUE && ng + hAdm >= bound) return
                val f = gWeight * ng + hWeight * (if (informed) ctx.h(tmp, informed = true) else hAdm)
                val move = encodeMove(blockIdx, dr, dc, edgeOrd)
                if (existing >= 0) {
                    store.update(existing, node, move, ng) // found a cheaper path → reopen
                    queue.push(f, existing)
                } else {
                    queue.push(f, store.insert(tmp, node, move, ng))
                }
            }

            // exit-first pruning
            var exited = false
            loop@ for (i in ctx.movable) {
                if (pos[i] < 0 || ctx.innerOf[i] >= 0) continue
                for ((k, gate) in ctx.gatesFor[i].withIndex()) {
                    if (ctx.canExit(i, pos[i], k, occ)) {
                        push(i, 0, 0, gate.edge.ordinal); exited = true; break@loop
                    }
                }
            }
            if (exited) continue

            for (i in ctx.movable) {
                if (pos[i] < 0) continue
                if (ctx.innerOf[i] >= 0) for ((k, gate) in ctx.gatesFor[i].withIndex()) {
                    if (ctx.canExit(i, pos[i], k, occ)) push(i, 0, 0, gate.edge.ordinal)
                }
                ctx.forEachSlide(i, pos[i], occ) { dr, dc -> push(i, dr, dc, -1) }
            }
        }
    }

    /**
     * Beam search by depth: expands whole move-count layers, keeping only the [width] most promising
     * states (lowest informed heuristic) of each. Returns the first solution shorter than [bound], or
     * null. Incomplete, so a null result proves nothing.
     */
    private fun beam(ctx: Context, width: Int, bound: Int, deadline: Long, shouldStop: () -> Boolean): SearchOutcome {
        val store = StateStore(ctx.n)
        val init = ctx.initialPositions()
        ctx.canonicalize(init)
        var layer = IntArrayList().apply { add(store.insert(init, parent = -1, move = 0, g = 0)) }
        val pos = IntArray(ctx.n)
        val tmp = IntArray(ctx.n)
        var expanded = 0
        var g = 0
        while (!layer.isEmpty() && g + 1 < bound) {
            g++
            val byScore = ArrayList<IntArrayList>()
            var goal = -1
            for (k in 0 until layer.size) {
                if ((++expanded and 0xFF) == 0 && (System.currentTimeMillis() > deadline || shouldStop())) {
                    return SearchOutcome(null, expanded, exhausted = false)
                }
                val node = layer[k]
                store.read(node, pos)
                val occ = ctx.occupancy(pos)

                fun push(blockIdx: Int, dr: Int, dc: Int, edgeOrd: Int) {
                    pos.copyInto(tmp)
                    ctx.move(tmp, blockIdx, dr, dc, edgeOrd)
                    ctx.canonicalize(tmp)
                    if (store.find(tmp) >= 0) return // layers are visited in depth order: never cheaper
                    if (g + ctx.h(tmp, informed = false) >= bound) return
                    val idx = store.insert(tmp, node, encodeMove(blockIdx, dr, dc, edgeOrd), g)
                    if (ctx.remaining(tmp) == 0) { goal = idx; return }
                    val score = ctx.h(tmp, informed = true)
                    while (byScore.size <= score) byScore += IntArrayList()
                    byScore[score].add(idx)
                }

                var exited = false
                loop@ for (i in ctx.movable) {
                    if (pos[i] < 0 || ctx.innerOf[i] >= 0) continue
                    for ((k, gate) in ctx.gatesFor[i].withIndex()) if (ctx.canExit(i, pos[i], k, occ)) {
                        push(i, 0, 0, gate.edge.ordinal); exited = true; break@loop
                    }
                }
                if (!exited) for (i in ctx.movable) {
                    if (pos[i] < 0) continue
                    if (ctx.innerOf[i] >= 0) for ((k, gate) in ctx.gatesFor[i].withIndex()) {
                        if (ctx.canExit(i, pos[i], k, occ)) push(i, 0, 0, gate.edge.ordinal)
                    }
                    ctx.forEachSlide(i, pos[i], occ) { dr, dc -> push(i, dr, dc, -1) }
                }
                if (goal >= 0) return SearchOutcome(store.path(goal, ctx), expanded, exhausted = false)
            }
            val next = IntArrayList()
            fill@ for (bucket in byScore) for (k in 0 until bucket.size) {
                if (next.size >= width) break@fill
                next.add(bucket[k])
            }
            layer = next
        }
        return SearchOutcome(null, expanded, exhausted = false)
    }

    /**
     * Like [beam], but one step is a whole drag: a block goes to any cell it can reach, and out if there is a
     * gate. [bound] and the layers count drags. If a block can leave for good, that is the only step tried.
     * With [partial] the way to the state with the fewest blocks is returned when not all of them get out.
     */
    private fun dragBeam(
        board: BoardState, ctx: Context, width: Int, bound: Int, deadline: Long, shouldStop: () -> Boolean, partial: Boolean = false,
    ): SearchOutcome {
        val store = StateStore(ctx.n)
        val init = ctx.initialPositions()
        ctx.canonicalize(init)
        var layer = IntArrayList().apply { add(store.insert(init, parent = -1, move = 0, g = 0)) }
        val pos = IntArray(ctx.n)
        val tmp = IntArray(ctx.n)
        val reached = Array(ctx.n) { IntArrayList() }
        var expanded = 0
        var fewest = ctx.remaining(init)
        var bestNode = -1
        val began = System.currentTimeMillis()
        var bestAt = began
        fun giveUp() = SearchOutcome(if (partial && bestNode >= 0) dragPlan(board, ctx, store, bestNode) else null, expanded, exhausted = false)
        var g = 0
        while (!layer.isEmpty() && g + 1 < bound) {
            g++
            val byScore = ArrayList<IntArrayList>()
            var goal = -1
            for (l in 0 until layer.size) {
                if (partial && bestNode >= 0 && (expanded and 0x3F) == 0) {
                    // nothing better for as long as it took to get here: play what there is
                    val now = System.currentTimeMillis()
                    if (now - bestAt > maxOf(ICE_IDLE_MS, bestAt - began)) return giveUp()
                }
                if ((++expanded and 0x3F) == 0 && (System.currentTimeMillis() > deadline || shouldStop())) {
                    return giveUp()
                }
                val node = layer[l]
                store.read(node, pos)
                val occ = ctx.occupancy(pos)

                fun push(i: Int, p: Int, edgeOrd: Int) {
                    pos.copyInto(tmp)
                    tmp[i] = p
                    if (edgeOrd >= 0) ctx.move(tmp, i, 0, 0, edgeOrd)
                    ctx.canonicalize(tmp)
                    if (store.find(tmp) >= 0 || g + ctx.remaining(tmp) >= bound) return
                    val idx = store.insert(tmp, node, (i shl 12) or ((edgeOrd + 1) shl 8) or p, g)
                    val left = ctx.remaining(tmp)
                    if (left == 0) { goal = idx; return }
                    if (left < fewest) { fewest = left; bestNode = idx; bestAt = System.currentTimeMillis() }
                    val score = ctx.h(tmp, informed = true)
                    while (byScore.size <= score) byScore += IntArrayList()
                    byScore[score].add(idx)
                }

                var exited = false
                search@ for (i in ctx.movable) {
                    reached[i].clear()
                    if (pos[i] < 0) continue
                    ctx.reach(i, pos[i], occ, reached[i])
                    for (r in 0 until reached[i].size) for ((k, gate) in ctx.gatesFor[i].withIndex()) {
                        if (!ctx.canExit(i, reached[i][r], k, occ)) continue
                        if (ctx.innerOf[i] >= 0) { push(i, reached[i][r], gate.edge.ordinal); continue }
                        push(i, reached[i][r], gate.edge.ordinal); exited = true; break@search
                    }
                }
                if (!exited) for (i in ctx.movable) if (pos[i] >= 0) for (r in 1 until reached[i].size) push(i, reached[i][r], -1)
                if (goal >= 0) return SearchOutcome(dragPlan(board, ctx, store, goal), expanded, exhausted = false)
            }
            val next = IntArrayList()
            fill@ for (bucket in byScore) for (k in 0 until bucket.size) {
                if (next.size >= width) break@fill
                next.add(bucket[k])
            }
            layer = next
        }
        return giveUp()
    }

    /** Turns the drags leading to [end] into slides around the blocks in the way (see [StateStore.path]). */
    private fun dragPlan(board: BoardState, ctx: Context, store: StateStore, end: Int): List<Move> {
        val actual = ctx.initialPositions()
        val parentPos = IntArray(ctx.n)
        val out = ArrayList<Move>()
        var now = board
        for (node in store.chain(end)) {
            store.read(store.parentOf(node), parentPos)
            val m = store.moveOf(node)
            val canon = m ushr 12
            val edgeOrd = ((m ushr 8) and 0xF) - 1
            val target = m and 0xFF
            val phys = ctx.blocks.indices.first { ctx.groupOf[it] == ctx.groupOf[canon] && actual[it] == parentPos[canon] }
            val id = ctx.blocks[phys].id
            val from = actual[phys]
            val moves = checkNotNull(Plans.route(now, id, target / ctx.cols - from / ctx.cols, target % ctx.cols - from % ctx.cols)) +
                if (edgeOrd >= 0) listOf(Move(id, 0, 0, Edge.entries[edgeOrd])) else emptyList()
            out += moves
            now = moves.fold(now) { b, move -> b.apply(move) }
            actual[phys] = target
            if (edgeOrd >= 0) ctx.move(actual, phys, 0, 0, edgeOrd)
        }
        return out
    }

    private companion object {
        val DRAG_BEAM_WIDTHS = intArrayOf(40, 200, 800)

        /** Beam widths tried in order; each one is bounded by the best solution so far. */
        val BEAM_WIDTHS = intArrayOf(200, 800)
        const val LONG_SOLUTION = 40
        const val ICE_ATTEMPT_MS = 4_000L
        const val ICE_BEAM_MS = 1_500L
        const val ICE_EXTRA_MS = 500L
        const val ICE_IDLE_MS = 250L
        val ICE_BEAM_WIDTHS = intArrayOf(40, 200)
        const val NO_BOUND = 1_000
    }

    // ---------------------------------------------------------------- move encoding

    private fun encodeMove(blockIdx: Int, dr: Int, dc: Int, edgeOrd: Int): Int =
        (blockIdx shl 16) or ((edgeOrd + 1) shl 12) or ((dr + 32) shl 6) or (dc + 32)

    // ---------------------------------------------------------------- static context

    /**
     * Position of a block = linear index (r * cols + c) of its bounding-box anchor (minR, minC); -1 = exited.
     * The inner layer of a two-layer block is an extra block (same id) whose position is [HIDDEN] until the
     * outer layer has exited.
     */
    private class Context(board: BoardState, targets: Set<Int>? = null) {
        val rows = board.rows
        val cols = board.cols
        private val layered = board.blocks.indices.filter { board.blocks[it].inner != null }
        val blocks: List<Block> = board.blocks +
            layered.map { i -> board.blocks[i].let { it.copy(color = it.inner ?: it.color, inner = null) } }
        val n = blocks.size

        /** Index of the block hidden inside block i, or -1. */
        val innerOf = IntArray(n) { -1 }.also { a -> layered.forEachIndexed { k, i -> a[i] = board.blocks.size + k } }
        private val isInner = BooleanArray(n) { it >= board.blocks.size }
        private val spanR = IntArray(n) { blocks[it].maxR - blocks[it].minR }
        private val spanC = IntArray(n) { blocks[it].maxC - blocks[it].minC }
        val offR: Array<IntArray> = Array(n) { i -> blocks[i].cells.map { it.r - blocks[i].minR }.toIntArray() }
        val offC: Array<IntArray> = Array(n) { i -> blocks[i].cells.map { it.c - blocks[i].minC }.toIntArray() }
        val gatesFor: Array<List<Gate>> = Array(n) { i ->
            val b = blocks[i]
            board.gates.filter { it.color == b.color && b.constraint.allows(it.edge.dr, it.edge.dc) }
        }

        /** Slides needed before an exit, if only walls and stones were on the board, by position. */
        private val exitDist: Array<IntArray> = run {
            val fixed = board.blocks.filter { it.isFixed }.flatMapTo(HashSet()) { it.cells }
            Array(n) { i -> if (blocks[i].isFixed) IntArray(0) else exitDistances(rows, cols, blocks[i], gatesFor[i], fixed) }
        }
        val movable: IntArray = blocks.indices.filter { !blocks[it].isFixed }.toIntArray()

        /** Blocks that have to leave: all movable ones unless only some targets are wanted. */
        private val goals: IntArray = if (targets == null) movable else movable.filter { it in targets }.toIntArray()

        /** Blocks that could leave if only walls, stones and ice were on the board, nearest first. */
        fun exitable(): List<Int> = movable.filter { exitDist[it][blocks[it].minR * cols + blocks[it].minC] != UNREACHABLE }
            .sortedBy { exitDist[it][blocks[it].minR * cols + blocks[it].minC] }

        /** group id per block; blocks in the same group are interchangeable. */
        val groupOf = IntArray(n)
        val groups: List<IntArray>

        init {
            require(rows * cols <= MAX_CELLS) { "Board too large for compact encoding (${rows}x$cols)" }
            val map = blocks.indices.groupBy { i ->
                listOf(blocks[i].color, blocks[i].constraint, blocks[i].isFixed, blocks[i].normalizedShape(),
                    // both parts of a two-layer block belong together: never interchangeable
                    if (isInner[i] || innerOf[i] >= 0) i else -1, i in goals)
            }
            map.values.forEachIndexed { gi, members -> members.forEach { groupOf[it] = gi } }
            groups = map.values.filter { it.size > 1 }.map { it.toIntArray() }
        }

        fun initialPositions(): IntArray =
            IntArray(n) { i -> if (isInner[i]) HIDDEN else blocks[i].minR * cols + blocks[i].minC }

        /** Applies a slide, or an exit when [edgeOrd] >= 0, to [pos]. */
        fun move(pos: IntArray, i: Int, dr: Int, dc: Int, edgeOrd: Int) {
            val p = pos[i]
            if (edgeOrd < 0) { pos[i] = p + dr * cols + dc; return }
            pos[i] = -1
            val inner = innerOf[i]
            if (inner >= 0) {
                val edge = Edge.entries[edgeOrd]
                val line = exitLine(i, p, edge)
                pos[inner] = when (edge) {
                    Edge.TOP -> line * cols + p % cols
                    Edge.BOTTOM -> (line - spanR[i]) * cols + p % cols
                    Edge.LEFT -> p - p % cols + line
                    Edge.RIGHT -> p - p % cols + line - spanC[i]
                }
            }
        }

        /** Same as [BoardState.exitLine]. */
        private fun exitLine(i: Int, p: Int, edge: Edge): Int {
            var best = -1
            for (g in gatesFor[i]) {
                if (g.edge != edge || !inFront(i, p, g)) continue
                val line = g.lastLine(rows, cols)
                val nearer = if (edge == Edge.TOP || edge == Edge.LEFT) line > best else line < best
                if (best < 0 || nearer) best = line
            }
            check(best >= 0) { "exit without a gate" }
            return best
        }

        /** Every cell of block i is in the gate's range and on the board's side of it. */
        private fun inFront(i: Int, p: Int, g: Gate): Boolean {
            for (j in offR[i].indices) {
                val r = p / cols + offR[i][j]
                val c = p % cols + offC[i][j]
                if (!g.covers(if (g.edge.isHorizontalEdge) c else r) || !g.isInside(r, c, rows, cols)) return false
            }
            return true
        }

        fun canonicalize(pos: IntArray) {
            for (grp in groups) {
                val vals = IntArray(grp.size) { pos[grp[it]] }
                vals.sort()
                for (k in grp.indices) pos[grp[k]] = vals[k]
            }
        }

        fun remaining(pos: IntArray): Int {
            var c = 0
            for (i in goals) if (pos[i] != -1) c++
            return c
        }

        /** Admissible heuristic, or – when [informed] – an inadmissible one that also counts blockers. */
        fun h(pos: IntArray, informed: Boolean): Int {
            var h = 0
            val occ = if (informed) occupancy(pos, scratchOcc) else null
            for (i in goals) {
                val p = pos[i]
                if (p == HIDDEN) h += if (informed) 2 else 1 // will need its own exit, and usually a slide
                if (p < 0) continue
                h += 1 + maxOf(exitDist[i][p], 0)
                if (occ != null) h += minBlockers(i, p, occ)
            }
            return h
        }

        private val scratchOcc = IntArray(rows * cols)

        /** Scratch marks for [minBlockers] (a block is "seen" when its entry equals the current stamp). */
        private val seenStamp = IntArray(n)
        private var stamp = 0

        /** Cells between a block at some position and a gate; the block can only exit if it is [inFront]. */
        private class Sweep(val inFront: Boolean, val cells: IntArray)

        /** Sweeps to every gate in [gatesFor] by block and position; computed once, this is the hottest data. */
        private val sweeps = Array(n) { arrayOfNulls<Array<Sweep>>(rows * cols) }

        private fun sweepsOf(i: Int, p: Int): Array<Sweep> = sweeps[i][p] ?: Array(gatesFor[i].size) { k ->
            val g = gatesFor[i][k]
            val own = HashSet<Int>()
            for (j in offR[i].indices) own += (p / cols + offR[i][j]) * cols + p % cols + offC[i][j]
            val cells = LinkedHashSet<Int>()
            for (cell in own) {
                var r = cell / cols + g.edge.dr
                var c = cell % cols + g.edge.dc
                while (r in 0 until rows && c in 0 until cols && g.isInside(r, c, rows, cols)) {
                    cells += r * cols + c
                    r += g.edge.dr; c += g.edge.dc
                }
            }
            Sweep(inFront(i, p, g), (cells - own).toIntArray())
        }.also { sweeps[i][p] = it }

        /** Minimum number of distinct blocks in the way between block i and any matching gate. */
        private fun minBlockers(i: Int, p: Int, occ: IntArray): Int {
            var best = Int.MAX_VALUE
            for (sweep in sweepsOf(i, p)) {
                if (++stamp == Int.MAX_VALUE) { seenStamp.fill(0); stamp = 1 }
                var seen = 0
                for (cell in sweep.cells) {
                    val o = occ[cell]
                    if (o != -1 && seenStamp[o] != stamp) { seenStamp[o] = stamp; if (++seen >= best) break }
                }
                if (seen < best) best = seen
                if (best == 0) break
            }
            return if (best == Int.MAX_VALUE) 0 else best
        }

        fun occupancy(pos: IntArray, occ: IntArray = IntArray(rows * cols)): IntArray {
            occ.fill(-1)
            for (i in 0 until n) {
                val p = pos[i]
                if (p < 0) continue
                val r0 = p / cols
                val c0 = p % cols
                for (k in offR[i].indices) occ[(r0 + offR[i][k]) * cols + c0 + offC[i][k]] = i
            }
            return occ
        }

        inline fun forEachSlide(i: Int, p: Int, occ: IntArray, emit: (Int, Int) -> Unit) {
            val r0 = p / cols
            val c0 = p % cols
            val constraint = blocks[i].constraint
            for (e in DIRS) {
                if (!constraint.allows(e[0], e[1])) continue
                var k = 1
                while (true) {
                    val dr = e[0] * k
                    val dc = e[1] * k
                    var ok = true
                    for (j in offR[i].indices) {
                        val r = r0 + offR[i][j] + dr
                        val c = c0 + offC[i][j] + dc
                        if (r < 0 || r >= rows || c < 0 || c >= cols) { ok = false; break }
                        val o = occ[r * cols + c]
                        if (o != -1 && o != i) { ok = false; break }
                    }
                    if (!ok) break
                    emit(dr, dc)
                    k++
                }
            }
        }

        /** Collects every position block i can be dragged to from p (p itself first). */
        fun reach(i: Int, p: Int, occ: IntArray, out: IntArrayList) {
            if (++reachMark == Int.MAX_VALUE) { reachStamp.fill(0); reachMark = 1 }
            out.add(p); reachStamp[p] = reachMark
            var next = 0
            while (next < out.size) {
                val at = out[next++]
                for (e in DIRS) {
                    if (!blocks[i].constraint.allows(e[0], e[1])) continue
                    val to = at + e[0] * cols + e[1]
                    var ok = true
                    for (j in offR[i].indices) {
                        val r = at / cols + offR[i][j] + e[0]
                        val c = at % cols + offC[i][j] + e[1]
                        if (r < 0 || r >= rows || c < 0 || c >= cols) { ok = false; break }
                        val o = occ[r * cols + c]
                        if (o != -1 && o != i) { ok = false; break }
                    }
                    if (ok && reachStamp[to] != reachMark) { reachStamp[to] = reachMark; out.add(to) }
                }
            }
        }

        private val reachStamp = IntArray(rows * cols)
        private var reachMark = 0

        /** True if block i at p can leave through its k-th gate ([gatesFor]) right now. */
        fun canExit(i: Int, p: Int, k: Int, occ: IntArray): Boolean {
            val sweep = sweepsOf(i, p)[k]
            if (!sweep.inFront) return false
            for (cell in sweep.cells) if (occ[cell] != -1) return false
            return true
        }

        companion object {
            const val HIDDEN = -2
            const val MAX_CELLS = 250 // positions and HIDDEN are stored in one unsigned byte
            val DIRS = arrayOf(intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1))
        }
    }

    // ---------------------------------------------------------------- compact storage

    /** Byte-packed states + open-addressing hash set keyed by state contents. */
    private class StateStore(private val n: Int) {
        private var data = ByteArray(n * 4096)
        private var parent = IntArray(4096)
        private var move = IntArray(4096)
        private var gArr = IntArray(4096)
        private var closedBits = java.util.BitSet()
        private var size = 0
        private var table = IntArray(1 shl 14) { -1 }

        fun g(idx: Int) = gArr[idx]
        fun parentOf(idx: Int) = parent[idx]
        fun moveOf(idx: Int) = move[idx]

        /** Nodes from the first one after the root to [end]. */
        fun chain(end: Int): List<Int> = generateSequence(end) { parent[it] }.takeWhile { parent[it] >= 0 }.toList().reversed()

        fun closed(idx: Int) = closedBits[idx]
        fun close(idx: Int) = closedBits.set(idx)

        fun read(idx: Int, out: IntArray) {
            val base = idx * n
            for (k in 0 until n) out[k] = (data[base + k].toInt() and 0xFF) - 2
        }

        private fun hash(pos: IntArray): Int {
            var h = 0x2545F491
            for (v in pos) h = (h xor (v + 1)) * 0x01000193
            return h xor (h ushr 15)
        }

        private fun equalsAt(idx: Int, pos: IntArray): Boolean {
            val base = idx * n
            for (k in 0 until n) if (data[base + k] != (pos[k] + 2).toByte()) return false
            return true
        }

        fun find(pos: IntArray): Int {
            val mask = table.size - 1
            var slot = hash(pos) and mask
            while (true) {
                val idx = table[slot]
                if (idx < 0) return -1
                if (equalsAt(idx, pos)) return idx
                slot = (slot + 1) and mask
            }
        }

        fun insert(pos: IntArray, parent: Int, move: Int, g: Int): Int {
            if (size == this.parent.size) grow()
            if (size * 2 >= table.size) rehash()
            val idx = size++
            val base = idx * n
            for (k in 0 until n) data[base + k] = (pos[k] + 2).toByte()
            this.parent[idx] = parent; this.move[idx] = move; gArr[idx] = g
            val mask = table.size - 1
            var slot = hash(pos) and mask
            while (table[slot] >= 0) slot = (slot + 1) and mask
            table[slot] = idx
            return idx
        }

        fun update(idx: Int, parent: Int, move: Int, g: Int) {
            this.parent[idx] = parent; this.move[idx] = move; gArr[idx] = g
            closedBits.clear(idx)
        }

        private fun grow() {
            val cap = parent.size * 2
            data = data.copyOf(cap * n)
            parent = parent.copyOf(cap); move = move.copyOf(cap); gArr = gArr.copyOf(cap)
        }

        private fun rehash() {
            val newTable = IntArray(table.size * 2) { -1 }
            val mask = newTable.size - 1
            val tmp = IntArray(n)
            for (idx in 0 until size) {
                read(idx, tmp)
                var slot = hash(tmp) and mask
                while (newTable[slot] >= 0) slot = (slot + 1) and mask
                newTable[slot] = idx
            }
            table = newTable
        }

        /**
         * Rebuilds the real move list. Stored states are canonical, so the moved block index is mapped
         * back to the physical block (same group, same anchor) while replaying from the initial board.
         */
        fun path(end: Int, ctx: Context): List<Move> {
            val chain = ArrayList<Int>()
            var cur = end
            while (parent[cur] >= 0) { chain += cur; cur = parent[cur] }
            chain.reverse()

            val actual = ctx.initialPositions()
            val parentPos = IntArray(n)
            val out = ArrayList<Move>(chain.size)
            for (node in chain) {
                read(parent[node], parentPos)
                val m = move[node]
                val canonIdx = m ushr 16
                val edgeOrd = ((m ushr 12) and 0xF) - 1
                val dr = ((m ushr 6) and 0x3F) - 32
                val dc = (m and 0x3F) - 32
                val anchor = parentPos[canonIdx]
                val group = ctx.groupOf[canonIdx]
                val phys = (0 until n).first { ctx.groupOf[it] == group && actual[it] == anchor }
                val id = ctx.blocks[phys].id
                if (edgeOrd >= 0) {
                    out += Move(id, 0, 0, Edge.entries[edgeOrd])
                } else {
                    out += Move(id, dr, dc)
                }
                ctx.move(actual, phys, dr, dc, edgeOrd)
            }
            return out
        }
    }

    /** Integer-priority bucket queue; LIFO inside a bucket (prefers deeper nodes on ties). */
    private class BucketQueue {
        private val buckets = ArrayList<IntArrayList>()
        private var minF = Int.MAX_VALUE
        private var count = 0

        fun push(f: Int, idx: Int) {
            while (buckets.size <= f) buckets += IntArrayList()
            buckets[f].add(idx)
            if (f < minF) minF = f
            count++
        }

        fun pop(): Int {
            if (count == 0) return -1
            while (buckets[minF].isEmpty()) minF++
            count--
            return buckets[minF].removeLast()
        }
    }

    private class IntArrayList {
        private var a = IntArray(16)
        private var s = 0
        val size: Int get() = s
        operator fun get(i: Int) = a[i]
        fun isEmpty() = s == 0
        fun add(v: Int) { if (s == a.size) a = a.copyOf(s * 2); a[s++] = v }
        fun removeLast(): Int = a[--s]
        fun clear() { s = 0 }
    }
}
