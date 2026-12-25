package com.farmblock.bot.solver

/** Colors used by blocks and gates. [argb] is a representative display color for debug drawing. */
enum class BlockColor(val label: String, val argb: Int) {
    RED("Red", 0xFFD32F2F.toInt()),
    BLUE("Blue", 0xFF2F4FD8.toInt()),
    LIGHT_BLUE("LightBlue", 0xFF40A0FF.toInt()),
    DARK_GREEN("DarkGreen", 0xFF1B7A1F.toInt()),
    LIGHT_GREEN("LightGreen", 0xFF37C616.toInt()),
    CYAN("Cyan", 0xFF19E4B7.toInt()),
    YELLOW("Yellow", 0xFFF5C518.toInt()),
    ORANGE("Orange", 0xFFFF8B2E.toInt()),
    PINK("Pink", 0xFFE458E7.toInt()),
    PURPLE("Purple", 0xFF8E44D8.toInt()),
    GRAY_STONE("GrayStone", 0xFF8A9BB0.toInt()),
    EMPTY_BROWN("EmptyBrown", 0xFF7E5134.toInt()),

    /**
     * A frozen block ("secret block", level 25): it can't move and its color is hidden. The number on it falls
     * when other blocks leave; at 0 the ice breaks and an ordinary block appears. Fixed until then.
     */
    ICE("Ice", 0xFF9FE8FA.toInt()),

    /** A cell of the bounding grid that is not part of the board (notch in the frame). Always fixed. */
    WALL("Wall", 0xFF4A3226.toInt());

    /** True for colors that represent a real, colored (exit-able) block. */
    val isBlockColor: Boolean get() = this != GRAY_STONE && this != EMPTY_BROWN && this != WALL && this != ICE
}

/** Movement restriction of a block. `<->` arrow blocks are [HORIZONTAL]. */
enum class AxisConstraint {
    FREE, HORIZONTAL, VERTICAL;

    fun allows(dr: Int, dc: Int): Boolean = when (this) {
        FREE -> true
        HORIZONTAL -> dr == 0
        VERTICAL -> dc == 0
    }
}

/** Board edge. (dr, dc) is the outward direction. */
enum class Edge(val dr: Int, val dc: Int) {
    TOP(-1, 0), BOTTOM(1, 0), LEFT(0, -1), RIGHT(0, 1);

    val isHorizontalEdge: Boolean get() = this == TOP || this == BOTTOM

    /** Index along the edge (column for TOP/BOTTOM, row for LEFT/RIGHT) of a cell. */
    fun indexOf(cell: Cell): Int = if (isHorizontalEdge) cell.c else cell.r
}

data class Cell(val r: Int, val c: Int) {
    override fun toString() = "($r,$c)"
}

data class Block(
    val id: Int,
    val color: BlockColor,
    val cells: List<Cell>,
    val constraint: AxisConstraint = AxisConstraint.FREE,
    val isFixed: Boolean = false,
    /**
     * Color of the inner layer of a two-layer block, or null. Such a block first leaves through a gate of
     * its (outer) [color]; that only strips the outer layer, and a block of the same shape with this color
     * stays on the board, touching the gate.
     */
    val inner: BlockColor? = null,
) {
    init {
        require(cells.isNotEmpty()) { "Block $id has no cells" }
    }

    val minR: Int get() = cells.minOf { it.r }
    val maxR: Int get() = cells.maxOf { it.r }
    val minC: Int get() = cells.minOf { it.c }
    val maxC: Int get() = cells.maxOf { it.c }

    /** Center of the block in fractional cell units (row, col), e.g. a 1x1 block at (0,0) -> (0.5, 0.5). */
    val centerR: Double get() = cells.sumOf { it.r + 0.5 } / cells.size
    val centerC: Double get() = cells.sumOf { it.c + 0.5 } / cells.size

    fun translated(dr: Int, dc: Int): Block = copy(cells = cells.map { Cell(it.r + dr, it.c + dc) })

    /** Shape normalized to its own bounding box, sorted (used for canonical equivalence). */
    fun normalizedShape(): List<Cell> {
        val r0 = minR
        val c0 = minC
        return cells.map { Cell(it.r - r0, it.c - c0) }.sortedWith(compareBy({ it.r }, { it.c }))
    }
}

/**
 * A colored exit covering indices `[startIdx, startIdx + length)` along an edge that faces [edge].
 *
 * Gates usually sit on the border of the bounding grid ([line] = [BORDER]). On boards with notches they can
 * also sit on an inner edge (level 23): then [line] is the row (TOP/BOTTOM) or column (LEFT/RIGHT) of the
 * board cells right in front of the gate.
 */
data class Gate(val edge: Edge, val startIdx: Int, val length: Int, val color: BlockColor, val line: Int = BORDER) {
    val endExclusive: Int get() = startIdx + length
    fun covers(idx: Int): Boolean = idx >= startIdx && idx < endExclusive

    /** Row or column of the last board cells in front of the gate. */
    fun lastLine(rows: Int, cols: Int): Int = if (line != BORDER) line else when (edge) {
        Edge.TOP, Edge.LEFT -> 0
        Edge.BOTTOM -> rows - 1
        Edge.RIGHT -> cols - 1
    }

    /** True for cells on the board's side of the gate, i.e. not beyond it. */
    fun isInside(r: Int, c: Int, rows: Int, cols: Int): Boolean = when (edge) {
        Edge.TOP -> r >= lastLine(rows, cols)
        Edge.BOTTOM -> r <= lastLine(rows, cols)
        Edge.LEFT -> c >= lastLine(rows, cols)
        Edge.RIGHT -> c <= lastLine(rows, cols)
    }

    companion object {
        const val BORDER = -1
    }
}

/**
 * A move: slide block [blockId] by ([dr], [dc]) cells, or – when [exitEdge] is non-null –
 * push it out of the board through the matching gate on that edge (dr/dc are then 0).
 */
data class Move(val blockId: Int, val dr: Int, val dc: Int, val exitEdge: Edge? = null) {
    val isExit: Boolean get() = exitEdge != null

    override fun toString(): String =
        if (exitEdge != null) "Block#$blockId EXIT ${exitEdge.name}"
        else {
            val dir = when {
                dr < 0 -> "UP"; dr > 0 -> "DOWN"; dc < 0 -> "LEFT"; else -> "RIGHT"
            }
            "Block#$blockId $dir ${maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc))}"
        }
}

data class BoardState(
    val rows: Int,
    val cols: Int,
    val blocks: List<Block>,
    val gates: List<Gate>,
) {
    fun block(id: Int): Block? = blocks.firstOrNull { it.id == id }

    /** Puzzle is solved when every non-fixed block has left the board and nothing is frozen any more. */
    val isSolved: Boolean get() = blocks.none { !it.isFixed || it.color == BlockColor.ICE }

    val hasIce: Boolean get() = blocks.any { it.color == BlockColor.ICE }

    fun inBounds(cell: Cell): Boolean = cell.r in 0 until rows && cell.c in 0 until cols

    /** Returns the board after applying [move] (no legality check – use [PuzzleSolver.isLegal]). */
    fun apply(move: Move): BoardState {
        val b = block(move.blockId) ?: error("Unknown block ${move.blockId}")
        return if (move.exitEdge != null) {
            if (b.inner == null) copy(blocks = blocks.filter { it.id != b.id })
            else copy(blocks = blocks.map { if (it.id == b.id) peeled(b, move.exitEdge) else it })
        }
        else copy(blocks = blocks.map { if (it.id == b.id) it.translated(move.dr, move.dc) else it })
    }

    /** What is left of two-layer block [b] after its outer layer went through a gate on [edge]. */
    private fun peeled(b: Block, edge: Edge): Block {
        val line = exitLine(b, edge)
        return when (edge) {
            Edge.TOP -> b.translated(line - b.minR, 0)
            Edge.BOTTOM -> b.translated(line - b.maxR, 0)
            Edge.LEFT -> b.translated(0, line - b.minC)
            Edge.RIGHT -> b.translated(0, line - b.maxC)
        }.copy(color = b.inner ?: b.color, inner = null)
    }

    /**
     * Row or column at which [block] touches the gate it uses when it exits towards [edge]: the nearest
     * matching gate in front of it (anything farther away is behind the wall at that gate).
     */
    fun exitLine(block: Block, edge: Edge): Int {
        val gate = gates.filter { g ->
            g.edge == edge && g.color == block.color &&
                block.cells.all { g.covers(if (edge.isHorizontalEdge) it.c else it.r) && g.isInside(it.r, it.c, rows, cols) }
        }.minByOrNull { if (edge == Edge.TOP || edge == Edge.LEFT) -it.lastLine(rows, cols) else it.lastLine(rows, cols) }
        return (gate ?: Gate(edge, 0, 1, block.color)).lastLine(rows, cols)
    }

    /**
     * True when both boards have the same dimensions and the same multiset of blocks, compared by
     * (color, inner, constraint, isFixed, cells) and ignoring [Block.id] — the detector renumbers blocks on
     * every capture, so ids are not comparable across screenshots. Gates are ignored (they never move).
     */
    fun sameLayoutAs(other: BoardState): Boolean {
        if (rows != other.rows || cols != other.cols || blocks.size != other.blocks.size) return false
        return layoutKeys() == other.layoutKeys()
    }

    /**
     * True when every cell shows the same color on both boards, regardless of how the cells are grouped
     * into blocks or which arrows were read. Any slide or exit changes the cells some color occupies, so
     * this tells "before" from "after" a move while tolerating two touching same-colored blocks being
     * detected as one. Gates are ignored.
     */
    fun sameCellColorsAs(other: BoardState): Boolean =
        rows == other.rows && cols == other.cols && cellColors() == other.cellColors()

    private fun cellColors(): Map<Cell, Pair<BlockColor, BlockColor?>> =
        blocks.flatMap { b -> b.cells.map { it to (b.color to b.inner) } }.toMap()

    private data class LayoutKey(
        val color: BlockColor,
        val inner: BlockColor?,
        val constraint: AxisConstraint,
        val isFixed: Boolean,
        val cells: Set<Cell>,
    )

    /** Multiset of id-free block descriptors (as counts, so duplicate identical blocks are handled). */
    private fun layoutKeys(): Map<LayoutKey, Int> =
        blocks.groupingBy { LayoutKey(it.color, it.inner, it.constraint, it.isFixed, it.cells.toSet()) }.eachCount()

    /**
     * True if [block] could ever leave through some gate of this board, judged by its color, shape,
     * [AxisConstraint] and the cells that never become free (walls, stones); movable and frozen blocks are
     * ignored.
     * A movable block for which this is false makes the level unsolvable – in a real level that means
     * the board was misdetected.
     */
    fun canEverExit(block: Block): Boolean =
        canExitAs(block) && (block.inner == null || canExitAs(block.copy(color = block.inner)))

    private fun canExitAs(block: Block): Boolean {
        val fixed = blocks.filter { it.isFixed && it.color != BlockColor.ICE && it.id != block.id }.flatMapTo(HashSet()) { it.cells }
        return exitDistances(rows, cols, block, gates, fixed)[block.minR * cols + block.minC] != UNREACHABLE
    }

    /** Movable blocks that can never exit (see [canEverExit]). */
    fun unexitableBlocks(): List<Block> = blocks.filter { !it.isFixed && !canEverExit(it) }

    /** Structural validation: bounds, overlaps, gate ranges. Returns a list of problems (empty if OK). */
    fun validate(): List<String> {
        val problems = mutableListOf<String>()
        val seen = HashMap<Cell, Int>()
        val ids = HashSet<Int>()
        for (b in blocks) {
            if (!ids.add(b.id)) problems += "Duplicate block id ${b.id}"
            for (cell in b.cells) {
                if (!inBounds(cell)) problems += "Block ${b.id} cell $cell out of bounds"
                val prev = seen.put(cell, b.id)
                if (prev != null && prev != b.id) problems += "Blocks $prev and ${b.id} overlap at $cell"
            }
        }
        for (g in gates) {
            val max = if (g.edge.isHorizontalEdge) cols else rows
            if (g.startIdx < 0 || g.length <= 0 || g.endExclusive > max) problems += "Gate $g out of range"
            if (g.line != Gate.BORDER && g.line !in 0 until (if (g.edge.isHorizontalEdge) rows else cols)) problems += "Gate $g out of range"
        }
        return problems
    }

    /** ASCII rendering, handy for logs and tests. */
    fun toAscii(): String {
        val grid = Array(rows) { CharArray(cols) { '.' } }
        for (b in blocks) {
            val ch = when {
                b.color == BlockColor.WALL -> 'X'
                b.color == BlockColor.ICE -> 'I'
                b.isFixed -> '#'
                b.color == BlockColor.DARK_GREEN -> 'G'
                b.color == BlockColor.LIGHT_GREEN -> 'g'
                b.color == BlockColor.LIGHT_BLUE -> 'b'
                b.color == BlockColor.PURPLE -> 'V' // violet; P is pink
                else -> b.color.label.first()
            }
            for (cell in b.cells) if (inBounds(cell)) grid[cell.r][cell.c] = ch
        }
        return grid.joinToString("\n") { String(it) }
    }
}
