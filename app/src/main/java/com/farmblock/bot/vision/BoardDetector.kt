package com.farmblock.bot.vision

import android.graphics.Bitmap
import com.farmblock.bot.solver.AxisConstraint
import com.farmblock.bot.solver.Block
import com.farmblock.bot.solver.BlockColor
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Cell
import com.farmblock.bot.solver.Edge
import com.farmblock.bot.solver.Gate
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Grid size setting. rows/cols == 0 means auto-detect. */
data class GridSpec(val rows: Int, val cols: Int) {
    val isAuto: Boolean get() = rows <= 0 || cols <= 0
    override fun toString() = if (isAuto) "Auto" else "${cols}x$rows"

    companion object {
        val AUTO = GridSpec(0, 0)
        val DEFAULT = GridSpec(6, 6)

        /** Parses "Auto", "6x6", "7x8" (cols x rows). */
        fun parse(s: String?): GridSpec {
            if (s == null || s.equals("auto", true)) return AUTO
            val parts = s.lowercase().split('x', '×').mapNotNull { it.trim().toIntOrNull() }
            return if (parts.size == 2) GridSpec(rows = parts[1], cols = parts[0]) else DEFAULT
        }
    }
}

/**
 * Detects the Farm Block board in a portrait screenshot.
 *
 * Pipeline:
 *  1. Board box: rows/columns whose long run of pixels is "not grass" → outer wooden board.
 *  2. Grid: the wooden frame is ~[FRAME_RATIO] of a cell thick on every side, so
 *     cell = outerWidth / (cols + 2·FRAME_RATIO). In auto mode cols/rows are chosen by edge alignment.
 *  3. Cells: majority vote of HSV-classified pixels in each cell's central area.
 *  4. Blocks: 4-connected same-color cells (split where a dark seam separates two pieces).
 *     GrayStone → fixed block. White `<->` icons → HORIZONTAL / VERTICAL constraint.
 *  5. Gates: classify the frame strip next to each border cell; consecutive equal colors form a gate.
 */
class BoardDetector(
    private val frameRatio: Float = FRAME_RATIO,
) {

    fun detect(bitmap: Bitmap, grid: GridSpec = GridSpec.DEFAULT): DetectedBoard? =
        detect(PixelImage.fromBitmap(bitmap), grid)

    fun detect(img: PixelImage, grid: GridSpec = GridSpec.DEFAULT): DetectedBoard? {
        val outer = findBoardRect(img) ?: return null
        val (rows, cols) = if (grid.isAuto) autoGrid(img, outer) else grid.rows to grid.cols
        val cellW = outer.width / (cols + 2 * frameRatio)
        val cellH = outer.height / (rows + 2 * frameRatio)
        val gridRect = BoardRect(
            outer.left + frameRatio * cellW,
            outer.top + frameRatio * cellH,
            outer.right - frameRatio * cellW,
            outer.bottom - frameRatio * cellH,
        )
        return analyzeGrid(img, outer, gridRect, rows, cols)
    }

    /** Analyze a known grid rectangle (also used by tests / manual calibration). */
    fun analyzeGrid(img: PixelImage, outer: BoardRect, gridRect: BoardRect, rows: Int, cols: Int): DetectedBoard {
        val cellW = gridRect.width / cols
        val cellH = gridRect.height / rows
        val warnings = mutableListOf<String>()

        // ---- 3. cell colors
        var confSum = 0f
        val colors = List(rows) { r ->
            List(cols) { c ->
                val (color, share) = classifyCell(img, gridRect.left + c * cellW, gridRect.top + r * cellH, cellW, cellH)
                confSum += share
                color
            }
        }

        // ---- 4. blocks
        val blocks = groupBlocks(img, gridRect, cellW, cellH, colors, rows, cols)

        // ---- 5. gates
        val gates = detectGates(img, outer, gridRect, cellW, cellH, rows, cols)

        // ---- confidence
        var confidence = confSum / (rows * cols)
        val gateColors = gates.map { it.color }.toSet()
        val orphan = blocks.filter { !it.isFixed && it.color !in gateColors }
        if (orphan.isNotEmpty()) {
            warnings += "No gate found for block colors: ${orphan.map { it.color.label }.distinct()}"
            confidence *= 0.7f
        }
        if (blocks.none { !it.isFixed }) {
            warnings += "No movable blocks detected"
            confidence *= 0.3f
        }
        val ratio = cellW / cellH
        if (ratio < 0.8f || ratio > 1.25f) {
            warnings += "Cells are not square (%.2f) – grid size may be wrong".format(ratio)
            confidence *= 0.6f
        }

        return DetectedBoard(
            boardRect = outer,
            gridRect = gridRect,
            cellWidth = cellW,
            cellHeight = cellH,
            boardState = BoardState(rows, cols, blocks, gates),
            confidence = confidence.coerceIn(0f, 1f),
            cellColors = colors,
            warnings = warnings,
        )
    }

    // ------------------------------------------------------------------ 1. board rectangle

    fun findBoardRect(img: PixelImage): BoardRect? {
        val w = img.width
        val h = img.height
        val step = max(1, w / 360) // subsample for speed on large screenshots
        val y0 = (h * 0.10f).toInt()
        val y1 = (h * 0.90f).toInt()
        val minRun = (w * 0.55f).toInt()

        // rows that contain a long horizontal run of non-grass pixels
        val boardRow = BooleanArray(h)
        for (y in y0 until y1) {
            var run = 0
            var best = 0
            var gap = 0
            var x = 0
            while (x < w) {
                if (!ColorClassifier.isGrass(img.get(x, y))) {
                    run += step + gap; gap = 0
                    if (run > best) best = run
                } else {
                    gap += step
                    if (gap > 3 * step + 2) { run = 0; gap = 0 }
                }
                x += step
            }
            boardRow[y] = best >= minRun
        }
        // longest band of board rows (tolerating tiny gaps)
        var bestStart = -1
        var bestLen = 0
        var start = -1
        var lastTrue = -100
        val tolerance = max(2, h / 300)
        for (y in y0 until y1) {
            if (boardRow[y]) {
                if (start < 0 || y - lastTrue > tolerance) start = y
                lastTrue = y
                val len = y - start + 1
                if (len > bestLen) { bestLen = len; bestStart = start }
            }
        }
        if (bestLen < h * 0.12f) return null
        val top = bestStart
        val bottom = bestStart + bestLen - 1

        // columns: fraction of non-grass pixels inside the band
        val colFrac = FloatArray(w)
        val ys = (top..bottom step max(1, (bottom - top) / 120)).toList()
        for (x in 0 until w) {
            var cnt = 0
            for (y in ys) if (!ColorClassifier.isGrass(img.get(x, y))) cnt++
            colFrac[x] = cnt.toFloat() / ys.size
        }
        var bx = -1
        var bLen = 0
        var s = -1
        for (x in 0 until w) {
            if (colFrac[x] >= 0.6f) {
                if (s < 0) s = x
                val len = x - s + 1
                if (len > bLen) { bLen = len; bx = s }
            } else s = -1
        }
        if (bLen < w * 0.4f) return null
        return BoardRect(bx.toFloat(), top.toFloat(), (bx + bLen).toFloat(), (bottom + 1).toFloat())
    }

    // ------------------------------------------------------------------ 2. auto grid

    /** Chooses rows/cols in [MIN_N, MAX_N] by how well block edges align with the grid lines. */
    fun autoGrid(img: PixelImage, outer: BoardRect): Pair<Int, Int> {
        fun score(n: Int, horizontal: Boolean): Float {
            val len = if (horizontal) outer.width else outer.height
            val cell = len / (n + 2 * frameRatio)
            val start = (if (horizontal) outer.left else outer.top) + frameRatio * cell
            val crossStart = (if (horizontal) outer.top else outer.left) + frameRatio * cell
            val crossLen = (if (horizontal) outer.height else outer.width) - 2 * frameRatio * cell
            var onLine = 0f
            var offLine = 0f
            val samples = 80
            for (k in 1 until n) {
                val p = start + k * cell
                for (t in 0 until samples) {
                    val q = crossStart + crossLen * (t + 0.5f) / samples
                    onLine += gradient(img, p, q, horizontal)
                    offLine += gradient(img, p - cell / 2, q, horizontal)
                }
            }
            return (onLine + 1f) / (offLine + 1f)
        }

        val colScores = (MIN_N..MAX_N).associateWith { score(it, true) }
        val rowScores = (MIN_N..MAX_N).associateWith { score(it, false) }
        var best = DEFAULT_N to DEFAULT_N
        var bestScore = -1f
        for ((c, sc) in colScores) for ((r, sr) in rowScores) {
            val cw = outer.width / (c + 2 * frameRatio)
            val ch = outer.height / (r + 2 * frameRatio)
            val squareness = min(cw, ch) / max(cw, ch)
            if (squareness < 0.88f) continue
            val total = sc * sr * squareness
            if (total > bestScore) { bestScore = total; best = r to c }
        }
        return best
    }

    /** Color gradient magnitude across a line at position [p] (x if [acrossX]) and [q] along the line. */
    private fun gradient(img: PixelImage, p: Float, q: Float, acrossX: Boolean): Float {
        val d = max(1f, img.width / 360f)
        val a: Int
        val b: Int
        if (acrossX) {
            a = img.get((p - d).roundToInt(), q.roundToInt()); b = img.get((p + d).roundToInt(), q.roundToInt())
        } else {
            a = img.get(q.roundToInt(), (p - d).roundToInt()); b = img.get(q.roundToInt(), (p + d).roundToInt())
        }
        return colorDistance(a, b)
    }

    // ------------------------------------------------------------------ 3. cells

    /** Majority color of the cell's central area and the share of votes it received. */
    private fun classifyCell(img: PixelImage, x0: Float, y0: Float, w: Float, h: Float): Pair<BlockColor, Float> {
        val votes = IntArray(BlockColor.entries.size)
        val n = 11
        var total = 0
        for (i in 0 until n) for (j in 0 until n) {
            val x = x0 + w * (0.18f + 0.64f * i / (n - 1))
            val y = y0 + h * (0.18f + 0.64f * j / (n - 1))
            val c = ColorClassifier.classify(img.get(x.roundToInt(), y.roundToInt())) ?: continue
            votes[c.ordinal]++
            total++
        }
        if (total == 0) return BlockColor.EMPTY_BROWN to 0f
        val bestIdx = votes.indices.maxBy { votes[it] }
        return BlockColor.entries[bestIdx] to votes[bestIdx].toFloat() / (n * n)
    }

    // ------------------------------------------------------------------ 4. blocks

    private fun groupBlocks(
        img: PixelImage, grid: BoardRect, cellW: Float, cellH: Float,
        colors: List<List<BlockColor>>, rows: Int, cols: Int,
    ): List<Block> {
        val label = Array(rows) { IntArray(cols) { -1 } }
        val blocks = mutableListOf<Block>()
        var nextId = 1
        for (r in 0 until rows) for (c in 0 until cols) {
            val color = colors[r][c]
            if (color == BlockColor.EMPTY_BROWN || label[r][c] >= 0) continue
            val cells = mutableListOf<Cell>()
            val stack = ArrayDeque<Cell>()
            stack.addLast(Cell(r, c)); label[r][c] = nextId
            while (stack.isNotEmpty()) {
                val cur = stack.removeLast()
                cells += cur
                for ((dr, dc) in NEIGHBORS) {
                    val nr = cur.r + dr
                    val nc = cur.c + dc
                    if (nr !in 0 until rows || nc !in 0 until cols) continue
                    if (label[nr][nc] >= 0 || colors[nr][nc] != color) continue
                    if (color != BlockColor.GRAY_STONE && hasSeam(img, grid, cellW, cellH, cur, Cell(nr, nc))) continue
                    label[nr][nc] = nextId
                    stack.addLast(Cell(nr, nc))
                }
            }
            val fixed = color == BlockColor.GRAY_STONE
            val constraint = if (fixed) AxisConstraint.FREE else detectArrow(img, grid, cellW, cellH, cells)
            blocks += Block(nextId++, color, cells.sortedWith(compareBy({ it.r }, { it.c })), constraint, fixed)
        }
        return blocks
    }

    /** True when a dark seam separates two adjacent same-colored cells (= two different blocks). */
    private fun hasSeam(img: PixelImage, grid: BoardRect, cellW: Float, cellH: Float, a: Cell, b: Cell): Boolean {
        val horizontalNeighbor = a.r == b.r
        var seams = 0
        for (t in floatArrayOf(0.3f, 0.5f, 0.7f)) {
            // walk across the shared boundary from the center of a to the center of b
            val samples = 24
            var minV = 1f
            var edgeV = 0f
            for (k in 0..samples) {
                val f = k.toFloat() / samples
                val x: Float
                val y: Float
                if (horizontalNeighbor) {
                    x = grid.left + (min(a.c, b.c) + 0.5f + f) * cellW
                    y = grid.top + (a.r + t) * cellH
                } else {
                    x = grid.left + (a.c + t) * cellW
                    y = grid.top + (min(a.r, b.r) + 0.5f + f) * cellH
                }
                val v = Hsv.of(img.get(x.roundToInt(), y.roundToInt())).v
                if (k in samples * 3 / 8..samples * 5 / 8) minV = min(minV, v)
                if (k < samples / 5 || k > samples * 4 / 5) edgeV += v
            }
            edgeV /= (samples / 5 * 2).coerceAtLeast(1)
            if (minV < edgeV * 0.55f) seams++
        }
        return seams >= 3
    }

    /** Looks for a white `<->` (or vertical) arrow icon around the block centroid. */
    private fun detectArrow(img: PixelImage, grid: BoardRect, cellW: Float, cellH: Float, cells: List<Cell>): AxisConstraint {
        val cr = cells.sumOf { it.r + 0.5 } / cells.size
        val cc = cells.sumOf { it.c + 0.5 } / cells.size
        val cx = grid.left + cc * cellW
        val cy = grid.top + cr * cellH
        val hw = 0.6f * cellW
        val hh = 0.6f * cellH
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var count = 0
        val step = max(1f, cellW / 40f)
        var y = (cy - hh).toFloat()
        while (y <= cy + hh) {
            var x = (cx - hw).toFloat()
            while (x <= cx + hw) {
                val gx = ((x - grid.left) / cellW).toInt()
                val gy = ((y - grid.top) / cellH).toInt()
                if (cells.any { it.r == gy && it.c == gx } && ColorClassifier.isWhiteIcon(img.get(x.roundToInt(), y.roundToInt()))) {
                    count++
                    minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
                }
                x += step
            }
            y += step
        }
        val area = (2 * hw / step) * (2 * hh / step)
        if (count < area * 0.012f) return AxisConstraint.FREE
        val bw = maxX - minX + step
        val bh = maxY - minY + step
        return when {
            bw > bh * 1.8f && bw > cellW * 0.25f -> AxisConstraint.HORIZONTAL
            bh > bw * 1.8f && bh > cellH * 0.25f -> AxisConstraint.VERTICAL
            else -> AxisConstraint.FREE
        }
    }

    // ------------------------------------------------------------------ 5. gates

    private fun detectGates(
        img: PixelImage, outer: BoardRect, grid: BoardRect, cellW: Float, cellH: Float, rows: Int, cols: Int,
    ): List<Gate> {
        val gates = mutableListOf<Gate>()
        for (edge in Edge.entries) {
            val n = if (edge.isHorizontalEdge) cols else rows
            val colorsAlong = (0 until n).map { idx -> classifyFrame(img, outer, grid, cellW, cellH, edge, idx) }
            var i = 0
            while (i < n) {
                val col = colorsAlong[i]
                if (col == null) { i++; continue }
                var j = i
                while (j + 1 < n && colorsAlong[j + 1] == col) j++
                gates += Gate(edge, i, j - i + 1, col)
                i = j + 1
            }
        }
        return gates
    }

    /** Color of the frame strip beside border cell [idx] on [edge], or null if plain wood. */
    private fun classifyFrame(
        img: PixelImage, outer: BoardRect, grid: BoardRect, cellW: Float, cellH: Float, edge: Edge, idx: Int,
    ): BlockColor? {
        val votes = IntArray(BlockColor.entries.size)
        var total = 0
        val alongSamples = 9
        val acrossSamples = 4
        for (a in 0 until alongSamples) {
            val fa = 0.2f + 0.6f * a / (alongSamples - 1)
            for (b in 0 until acrossSamples) {
                val fb = 0.25f + 0.5f * b / (acrossSamples - 1) // 0 = outer border, 1 = grid edge
                val x: Float
                val y: Float
                when (edge) {
                    Edge.TOP -> { x = grid.left + (idx + fa) * cellW; y = outer.top + (grid.top - outer.top) * fb }
                    Edge.BOTTOM -> { x = grid.left + (idx + fa) * cellW; y = outer.bottom - (outer.bottom - grid.bottom) * fb }
                    Edge.LEFT -> { y = grid.top + (idx + fa) * cellH; x = outer.left + (grid.left - outer.left) * fb }
                    Edge.RIGHT -> { y = grid.top + (idx + fa) * cellH; x = outer.right - (outer.right - grid.right) * fb }
                }
                val c = ColorClassifier.classify(img.get(x.roundToInt(), y.roundToInt())) ?: continue
                votes[c.ordinal]++
                total++
            }
        }
        if (total == 0) return null
        val best = votes.indices.maxBy { votes[it] }
        val color = BlockColor.entries[best]
        val share = votes[best].toFloat() / (alongSamples * acrossSamples)
        return if (color.isBlockColor && share >= 0.4f) color else null
    }

    companion object {
        /** Wooden frame thickness relative to a cell (measured on the reference screenshot ≈ 0.39). */
        const val FRAME_RATIO = 0.39f
        const val MIN_N = 4
        const val MAX_N = 10
        const val DEFAULT_N = 6
        private val NEIGHBORS = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)

        fun colorDistance(a: Int, b: Int): Float {
            val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
            val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
            val db = (a and 0xFF) - (b and 0xFF)
            return kotlin.math.sqrt((dr * dr + dg * dg + db * db).toFloat())
        }
    }
}
