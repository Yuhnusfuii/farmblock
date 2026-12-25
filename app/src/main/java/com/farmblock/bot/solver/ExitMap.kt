package com.farmblock.bot.solver

/**
 * For every position of a block (linear index `r * cols + c` of its bounding-box anchor): the minimum number
 * of slides until it could leave straight through one of [gates], ignoring all movable blocks, or
 * [UNREACHABLE]. Works for any board shape: notches, holes and stones are simply [fixed] cells.
 */
internal fun exitDistances(
    rows: Int, cols: Int, block: Block, gates: List<Gate>, fixed: Set<Cell>,
): IntArray {
    val r0 = block.minR
    val c0 = block.minC
    val shape = block.cells.map { Cell(it.r - r0, it.c - c0) }
    fun free(r: Int, c: Int) = shape.all {
        val cell = Cell(r + it.r, c + it.c)
        cell.r in 0 until rows && cell.c in 0 until cols && cell !in fixed
    }

    val dist = IntArray(rows * cols) { UNREACHABLE }
    val queue = ArrayDeque<Int>()
    val usable = gates.filter { it.color == block.color && block.constraint.allows(it.edge.dr, it.edge.dc) }
    for (r in 0 until rows) for (c in 0 until cols) {
        if (!free(r, c)) continue
        val open = usable.any { g ->
            shape.all { s ->
                var rr = r + s.r
                var cc = c + s.c
                var clear = g.covers(if (g.edge.isHorizontalEdge) cc else rr) && g.isInside(rr, cc, rows, cols)
                while (clear && g.isInside(rr + g.edge.dr, cc + g.edge.dc, rows, cols)) {
                    rr += g.edge.dr; cc += g.edge.dc
                    clear = Cell(rr, cc) !in fixed
                }
                clear
            }
        }
        if (open) { dist[r * cols + c] = 0; queue += r * cols + c }
    }
    // slides are reversible, so walking away from the exits gives the distance towards them
    while (queue.isNotEmpty()) {
        val p = queue.removeFirst()
        for (e in Edge.entries) {
            if (!block.constraint.allows(e.dr, e.dc)) continue
            var r = p / cols + e.dr
            var c = p % cols + e.dc
            while (r in 0 until rows && c in 0 until cols && free(r, c)) {
                val q = r * cols + c
                if (dist[q] == UNREACHABLE) { dist[q] = dist[p] + 1; queue += q }
                r += e.dr; c += e.dc
            }
        }
    }
    return dist
}

internal const val UNREACHABLE = -1
