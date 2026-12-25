package com.farmblock.bot.vision

import android.graphics.Bitmap
import com.farmblock.bot.solver.AxisConstraint
import com.farmblock.bot.solver.Block
import com.farmblock.bot.solver.BlockColor
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Cell
import com.farmblock.bot.solver.Edge
import com.farmblock.bot.solver.Gate
import kotlin.math.abs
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
 *  1. Board box: long runs of "not grass" pixels; for irregular outlines the largest connected area of
 *     board colors → outer wooden board.
 *  2. Grid: the wooden frame is ~[FRAME_RATIO] of a cell thick on every side, so
 *     cell = outerWidth / (cols + 2·FRAME_RATIO). In auto mode cols/rows are chosen by edge alignment.
 *  3. Cells: majority vote of HSV-classified pixels in each cell's central area.
 *  4. Blocks: 4-connected same-color cells (split where a dark seam separates two pieces).
 *     GrayStone and cells outside a notched board → fixed block. White `<->` icons → HORIZONTAL / VERTICAL constraint.
 *     Smaller shapes of another color drawn inside a block are its inner layer ([Block.inner]).
 *  5. Gates: classify the frame strip on every edge between the board and the outside, including notches and
 *     holes; consecutive equal colors form a gate.
 */
class BoardDetector(
    private val frameRatio: Float = FRAME_RATIO,
) {

    fun detect(bitmap: Bitmap, grid: GridSpec = GridSpec.AUTO): DetectedBoard? =
        detect(PixelImage.fromBitmap(bitmap), grid)

    /**
     * A manual [grid] is only a preference: board sizes change from level to level, so when it clearly
     * doesn't fit this board (stretched cells, blocks that match no gate) and the auto-detected size
     * does, the auto size is used. See [detectExact] to force a size.
     */
    fun detect(img: PixelImage, grid: GridSpec = GridSpec.AUTO): DetectedBoard? =
        detectAny(img, grid)?.takeIf(::looksReal)

    /** Popups (time up, level complete) have a big frame too, but their "cells" are a mix of colors. */
    private fun looksReal(d: DetectedBoard) =
        d.confidence >= MIN_CONFIDENCE || d.boardState.blocks.none { !it.isFixed } // empty, or only ice left

    private fun detectAny(img: PixelImage, grid: GridSpec): DetectedBoard? {
        val outer = findBoardRect(img) ?: return null
        val (autoRows, autoCols) = autoGrid(img, outer)
        if (grid.isAuto) return analyze(img, outer, autoRows, autoCols)
        val manual = analyze(img, outer, grid.rows, grid.cols)
        if (fits(manual) || (autoRows == grid.rows && autoCols == grid.cols)) return manual
        val auto = analyze(img, outer, autoRows, autoCols)
        // neither is perfect: a manual size with stretched cells is certainly wrong
        if (!fits(auto)) return if (squareness(manual) >= MIN_SQUARENESS) manual else auto
        return auto.copy(warnings = auto.warnings + "Grid setting $grid doesn't fit this board, using ${autoCols}x$autoRows")
    }

    /** Detects the board with a grid size that is already known (e.g. while a level is being played). */
    fun detectExact(img: PixelImage, rows: Int, cols: Int): DetectedBoard? =
        findBoardRect(img)?.let { analyze(img, it, rows, cols) }?.takeIf(::looksReal)

    /**
     * Quick look at a board that was detected before: the frame, the outside cells and the gates never change
     * during a level, so only cells and blocks are read again. Arrows are not looked for. Says nothing about
     * whether the board is still on the screen; use [detectExact] for that.
     */
    fun follow(img: PixelImage, known: DetectedBoard): DetectedBoard =
        analyzeGrid(img, known.boardRect, known.gridRect, known.boardState.rows, known.boardState.cols, known)

    private fun fits(d: DetectedBoard): Boolean =
        squareness(d) >= MIN_SQUARENESS && d.boardState.unexitableBlocks().isEmpty()

    private fun squareness(d: DetectedBoard) = min(d.cellWidth, d.cellHeight) / max(d.cellWidth, d.cellHeight)

    private fun analyze(img: PixelImage, outer: BoardRect, rows: Int, cols: Int): DetectedBoard {
        val d = analyzeIn(img, outer, rows, cols)
        if (d.boardState.blocks.none { it.color == BlockColor.WALL }) return d
        // notches in the sides make the "long run" rule measure the board too narrow (level 27: 7 px per side)
        val shape = findShapeRect(img)
        return if (shape == null || shape == outer) d else analyzeIn(img, shape, rows, cols)
    }

    private fun analyzeIn(img: PixelImage, outer: BoardRect, rows: Int, cols: Int): DetectedBoard {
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
    fun analyzeGrid(
        screen: PixelImage, outer: BoardRect, gridRect: BoardRect, rows: Int, cols: Int, known: DetectedBoard? = null,
    ): DetectedBoard {
        val cellW = gridRect.width / cols
        val cellH = gridRect.height / rows
        val warnings = mutableListOf<String>()

        // everything below works on a flat picture of the board with equal cells
        val img = Perspective(outer, gridRect, screen.width).flatten(screen)

        // ---- cells of the bounding grid that are not part of the board
        val walls = known?.boardState?.blocks?.filter { it.color == BlockColor.WALL }?.flatMap { it.cells }?.toSet()
        val outside = List(rows) { r ->
            List(cols) { c ->
                if (walls != null) Cell(r, c) in walls
                else offBoardShare(img, gridRect, cellW, cellH, r, c) >= WALL_MIN_SHARE
            }
        }

        // ---- 3. + 4. cell colors and blocks. Inner layers are painted over with the color around them
        // first; candidates that turn out not to match their block's shape are dropped and it is redone.
        var layers = findLayers(img, gridRect, cellW, cellH, rows, cols)
        var confSum = 0f
        var colors: List<List<BlockColor>>
        var rawBlocks: List<Block>
        while (true) {
            confSum = 0f
            colors = List(rows) { r ->
                List(cols) { c ->
                    if (outside[r][c]) {
                        confSum += 1f
                        return@List BlockColor.WALL
                    }
                    val (color, share) = classifyCell(img, layers, gridRect.left + c * cellW, gridRect.top + r * cellH, cellW, cellH)
                    confSum += share
                    color
                }
            }
            rawBlocks = groupBlocks(img, layers, gridRect, cellW, cellH, colors, rows, cols, arrows = known == null)
            val byBlock = rawBlocks.associateWith { b -> layers.items.filter { it.matches(b) } }
            val valid = byBlock.values.filter { it.size == 1 }.map { it.single() }
            if (valid.size == layers.items.size) {
                rawBlocks = byBlock.map { (b, l) -> if (l.isEmpty()) b else b.copy(inner = l.single().color) }
                break
            }
            layers = layers.keeping(valid)
        }

        // ---- 5. gates
        val gates = known?.boardState?.gates ?: repairShades(detectGates(img, gridRect, cellW, cellH, colors), rawBlocks)
        val blocks = repairConstraints(rawBlocks, gates, rows, cols, warnings)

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
            widening = EDGE_LEAN / screen.width,
        )
    }

    // ------------------------------------------------------------------ 1. board rectangle

    /**
     * Bounding box of the board including its frame. The long-run rule is exact for (nearly) rectangular
     * boards but only sees the middle of a board with an irregular outline (level 23), so it is checked
     * against the outline of the connected board-colored area, which works for any shape.
     */
    fun findBoardRect(img: PixelImage): BoardRect? {
        val solid = findSolidRect(img)
        val shape = findShapeRect(img) ?: return solid
        if (solid == null) return shape
        val tolerance = RECT_TOLERANCE * img.width
        val same = abs(solid.left - shape.left) <= tolerance && abs(solid.right - shape.right) <= tolerance &&
            abs(solid.top - shape.top) <= tolerance && abs(solid.bottom - shape.bottom) <= tolerance
        return if (same) solid else shape
    }

    /** Bounding box of the largest connected area of wood, floor, block and gate colors. */
    private fun findShapeRect(img: PixelImage): BoardRect? {
        val step = max(1, img.width / 300)
        val w = img.width / step
        val h = img.height / step
        val todo = BooleanArray(w * h) { k ->
            val y = k / w
            y in (h * 0.10f).toInt()..(h * 0.90f).toInt() && isBoardPixel(img.get(k % w * step, y * step))
        }
        var best = IntArray(0)
        val queue = IntArray(w * h)
        for (start in todo.indices) {
            if (!todo[start]) continue
            var size = 0
            var next = 0
            queue[size++] = start
            todo[start] = false
            while (next < size) {
                val x = queue[next] % w
                val y = queue[next++] / w
                for ((dy, dx) in NEIGHBORS) for (d in 1..2) { // may jump over a one pixel wide dark outline
                    val xx = x + dx * d
                    val yy = y + dy * d
                    if (xx !in 0 until w || yy !in 0 until h || !todo[yy * w + xx]) continue
                    todo[yy * w + xx] = false
                    queue[size++] = yy * w + xx
                }
            }
            if (size > best.size) best = queue.copyOf(size)
        }
        if (best.isEmpty()) return null
        val first = IntArray(h) { Int.MAX_VALUE }
        val last = IntArray(h) { -1 }
        for (k in best) {
            first[k / w] = min(first[k / w], k % w)
            last[k / w] = max(last[k / w], k % w)
        }
        val ys = (0 until h).filter { last[it] >= 0 }
        val top = ys.first() * step.toFloat()
        val bottom = (ys.last() + 1) * step.toFloat()
        // The sides lean outwards towards the bottom (see [classifyFrame]): undo that before comparing rows.
        // The few outermost rows are ignored as noise.
        val halfWidth = (last.max() - ys.minOf { first[it] } + 1) * step / 2f
        val lean = EDGE_LEAN * halfWidth / img.width
        fun spread(y: Int) = lean * (y * step - (top + EDGE_PIVOT * (bottom - top)))
        val skip = min(max(3, ys.size / 25), ys.size - 1)
        val left = ys.map { first[it] * step + spread(it) }.sorted()[skip]
        val right = ys.map { (last[it] + 1) * step - spread(it) }.sortedDescending()[skip]
        if (right - left < img.width * 0.4f || bottom - top < img.height * 0.12f) return null
        return BoardRect(left, top, right, bottom)
    }

    private fun isBoardPixel(argb: Int): Boolean {
        if (ColorClassifier.isGrass(argb)) return false
        val color = ColorClassifier.classify(argb) ?: return false
        if (color != BlockColor.EMPTY_BROWN) return true
        val c = Hsv.of(argb)
        return c.h < 30f && c.v > 0.3f && c.v < 0.75f // not the bare earth around the board
    }

    private fun findSolidRect(img: PixelImage): BoardRect? {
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
        // the shadow at the foot of the frame can look like grass for ~10 rows (level 14)
        val tolerance = max(2, h / 80)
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
        var lastCol = -100
        val colTolerance = max(2, w / 200) // a thin greenish edge line must not cut the board in two
        for (x in 0 until w) {
            if (colFrac[x] >= 0.6f) {
                if (s < 0 || x - lastCol > colTolerance) s = x
                lastCol = x
                val len = x - s + 1
                if (len > bLen) { bLen = len; bx = s }
            }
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
            val frame = frameRatio * cell
            val view = Perspective(outer, BoardRect(outer.left + frame, outer.top + frame, outer.right - frame, outer.bottom - frame), img.width)
            var onLine = 0f
            var offLine = 0f
            val samples = 80
            for (k in 1 until n) {
                val p = start + k * cell
                for (t in 0 until samples) {
                    val q = crossStart + crossLen * (t + 0.5f) / samples
                    onLine += gradient(img, view, p, q, horizontal)
                    offLine += gradient(img, view, p - cell / 2, q, horizontal)
                }
            }
            // averages, not sums: a grid with twice as many lines contains all real ones, too
            val points = (n - 1) * samples
            return (onLine / points + 1f) / (offLine / points + 1f)
        }

        val colScores = (MIN_N..MAX_N).associateWith { score(it, true) }
        val rowScores = (MIN_N..MAX_N).associateWith { score(it, false) }
        var best = DEFAULT_N to DEFAULT_N
        var bestScore = -1f
        for ((c, sc) in colScores) for ((r, sr) in rowScores) {
            val cw = outer.width / (c + 2 * frameRatio)
            val ch = outer.height / (r + 2 * frameRatio)
            val squareness = min(cw, ch) / max(cw, ch)
            // Real cells are square (≥ 0.97 measured). One row too many still gives ~0.90 on tall boards, and
            // the edges of inner layers can make it win on alignment (level 19: 6x9 was read as 6x10).
            if (squareness < MIN_SQUARENESS) continue
            val total = sc * sr * squareness
            if (total > bestScore) { bestScore = total; best = r to c }
        }
        return best
    }

    /** Color gradient magnitude across a line at position [p] (x if [acrossX]) and [q] along the line. */
    private fun gradient(img: PixelImage, view: Perspective, p: Float, q: Float, acrossX: Boolean): Float {
        val d = max(1f, img.width / 360f)
        val y = view.y(if (acrossX) q else p)
        val x = view.x(if (acrossX) p else q, y)
        val dx = if (acrossX) d else 0f
        val dy = if (acrossX) 0f else d
        val before = img.get((x - dx).roundToInt(), (y - dy).roundToInt())
        val on = img.get(x.roundToInt(), y.roundToInt())
        val after = img.get((x + dx).roundToInt(), (y + dy).roundToInt())
        // the thin dark lines between floor cells have the same color on both sides
        return max(colorDistance(before, after), min(colorDistance(before, on), colorDistance(on, after)))
    }

    // ------------------------------------------------------------------ 3. inner layers

    /** An inner-layer candidate: a shape of [color] surrounded by [outer]; bounds in cell units. */
    private class Layer(
        val color: BlockColor, val outer: BlockColor,
        val minR: Float, val maxR: Float, val minC: Float, val maxC: Float,
    ) {
        /**
         * The inner shape is the block's own shape scaled by ~0.6. It is shrunk around one of the block's
         * cells (the corner of an L, the junction of a T), so it is inside the block but often off-center.
         */
        fun matches(b: Block): Boolean {
            if (b.isFixed || b.color != outer) return false
            val h = b.maxR - b.minR + 1
            val w = b.maxC - b.minC + 1
            return (maxR - minR) / h in LAYER_SCALE && (maxC - minC) / w in LAYER_SCALE &&
                minR > b.minR - LAYER_SLACK && maxR < b.maxR + 1 + LAYER_SLACK &&
                minC > b.minC - LAYER_SLACK && maxC < b.maxC + 1 + LAYER_SLACK
        }
    }

    /** Inner layers plus a sample map ([LAYER_RES] samples per cell) telling which layer covers a point. */
    private class Layers(
        val items: List<Layer>, private val map: IntArray, private val w: Int, private val h: Int,
        private val grid: BoardRect, private val cellW: Float, private val cellH: Float,
    ) {
        fun at(x: Float, y: Float): Layer? {
            if (items.isEmpty()) return null
            val i = ((x - grid.left) / cellW * LAYER_RES).toInt()
            val j = ((y - grid.top) / cellH * LAYER_RES).toInt()
            if (i !in 0 until w || j !in 0 until h) return null
            return items.getOrNull(map[j * w + i])
        }

        fun keeping(valid: List<Layer>): Layers {
            val newIndex = IntArray(items.size) { valid.indexOf(items[it]) }
            val newMap = IntArray(map.size) { if (map[it] < 0) -1 else newIndex[map[it]] }
            return Layers(valid, newMap, w, h, grid, cellW, cellH)
        }
    }

    /**
     * Finds shapes of one block color that are completely surrounded by a single other block color and are
     * big enough not to be part of a face (nose ≈ 0.02 cell², smallest inner layer ≈ 0.37 cell²).
     */
    private fun findLayers(img: PixelImage, grid: BoardRect, cellW: Float, cellH: Float, rows: Int, cols: Int): Layers {
        val w = cols * LAYER_RES
        val h = rows * LAYER_RES
        fun sample(i: Int, j: Int): BlockColor? {
            val x = grid.left + (i + 0.5f) / LAYER_RES * cellW
            val y = grid.top + (j + 0.5f) / LAYER_RES * cellH
            return ColorClassifier.classify(img.get(x.roundToInt(), y.roundToInt()))
        }
        val cls = Array(w * h) { sample(it % w, it / w) }
        val map = IntArray(w * h) { -1 }
        val items = mutableListOf<Layer>()
        val comp = IntArray(w * h) { -1 }
        val queue = IntArray(w * h)
        var nextComp = 0
        for (start in cls.indices) {
            val color = cls[start]
            if (color == null || !color.isBlockColor || comp[start] >= 0) continue
            val id = nextComp++
            var head = 0
            var tail = 0
            queue[tail++] = start; comp[start] = id
            var minX = w; var maxX = 0; var minY = h; var maxY = 0
            while (head < tail) {
                val k = queue[head++]
                val x = k % w
                val y = k / w
                minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
                for ((dy, dx) in NEIGHBORS) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val n = ny * w + nx
                    if (comp[n] < 0 && cls[n] == color) { comp[n] = id; queue[tail++] = n }
                }
            }
            if (tail < LAYER_MIN_AREA * LAYER_RES * LAYER_RES) continue

            // which colors lie just outside the shape's bounds in each direction?
            val votes = IntArray(BlockColor.entries.size)
            var total = 0
            for (i in 0 until tail) {
                val x = queue[i] % w
                val y = queue[i] / w
                for ((dy, dx) in NEIGHBORS) {
                    val ax = x + dx
                    val ay = y + dy
                    if (ax in 0 until w && ay in 0 until h && comp[ay * w + ax] == id) continue
                    val nx = x + LAYER_RING * dx
                    val ny = y + LAYER_RING * dy
                    val inside = nx in 0 until w && ny in 0 until h
                    if (inside && comp[ny * w + nx] == id) continue // a hole (face detail)
                    // perspective pushes border blocks a little outside the uniform grid: read the image there
                    val c = (if (inside) cls[ny * w + nx] else sample(nx, ny)) ?: continue
                    votes[c.ordinal]++; total++
                }
            }
            val best = votes.indices.maxBy { votes[it] }
            val outer = BlockColor.entries[best]
            if (total == 0 || !outer.isBlockColor || outer == color || votes[best] < LAYER_MIN_ENCLOSED * total) continue
            for (i in 0 until tail) map[queue[i]] = items.size
            items += Layer(
                color, outer,
                minY.toFloat() / LAYER_RES, (maxY + 1f) / LAYER_RES, minX.toFloat() / LAYER_RES, (maxX + 1f) / LAYER_RES,
            )
        }
        return Layers(items, map, w, h, grid, cellW, cellH)
    }

    // ------------------------------------------------------------------ 3b. cells

    /** Majority color of the cell's central area and the share of votes it received. */
    private fun classifyCell(img: PixelImage, layers: Layers, x0: Float, y0: Float, w: Float, h: Float): Pair<BlockColor, Float> {
        val votes = IntArray(BlockColor.entries.size)
        val n = 11
        var total = 0
        for (i in 0 until n) for (j in 0 until n) {
            val x = x0 + w * (0.18f + 0.64f * i / (n - 1))
            val y = y0 + h * (0.18f + 0.64f * j / (n - 1))
            val c = layers.at(x, y)?.outer ?: ColorClassifier.classify(img.get(x.roundToInt(), y.roundToInt())) ?: continue
            votes[c.ordinal]++
            total++
        }
        val bestIdx = votes.indices.maxBy { votes[it] }
        val color = if (total == 0) BlockColor.EMPTY_BROWN else BlockColor.entries[bestIdx]
        return color to votes[bestIdx].toFloat() / (n * n)
    }

    /**
     * Share of a cell that is not part of the board: grass, bare earth or frame wood (paler than the floor).
     * Boards can have any outline (level 20: a notch, level 23: a diamond), so cells of the bounding grid
     * can lie outside. They can still contain a colored gate, so this can't be decided by majority.
     */
    private fun offBoardShare(img: PixelImage, grid: BoardRect, cellW: Float, cellH: Float, r: Int, c: Int): Float {
        val n = 16
        var off = 0
        for (i in 0 until n) for (j in 0 until n) {
            val y = grid.top + (r + 0.1f + 0.8f * (j + 0.5f) / n) * cellH
            val x = grid.left + (c + 0.1f + 0.8f * (i + 0.5f) / n) * cellW
            val hsv = Hsv.of(img.get(x.roundToInt(), y.roundToInt()))
            val ground = hsv.h >= 34f && hsv.h < 110f && hsv.s > 0.2f && hsv.v < 0.6f
            val frame = hsv.s < FLOOR_MIN_S && hsv.v > 0.25f && ColorClassifier.classify(hsv) == BlockColor.EMPTY_BROWN
            if (ground || frame) off++
        }
        return off.toFloat() / (n * n)
    }

    // ------------------------------------------------------------------ 4. blocks

    private fun groupBlocks(
        img: PixelImage, layers: Layers, grid: BoardRect, cellW: Float, cellH: Float,
        colors: List<List<BlockColor>>, rows: Int, cols: Int, arrows: Boolean,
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
                    if (color.isBlockColor && hasSeam(img, layers, grid, cellW, cellH, cur, Cell(nr, nc))) continue
                    label[nr][nc] = nextId
                    stack.addLast(Cell(nr, nc))
                }
            }
            val fixed = !color.isBlockColor // stone, wall or ice
            val constraint = if (fixed || !arrows) AxisConstraint.FREE else detectArrow(img, grid, cellW, cellH, cells, color)
            blocks += Block(nextId++, color, cells.sortedWith(compareBy({ it.r }, { it.c })), constraint, fixed)
        }
        return blocks
    }

    /** True when a dark seam separates two adjacent same-colored cells (= two different blocks). */
    private fun hasSeam(img: PixelImage, layers: Layers, grid: BoardRect, cellW: Float, cellH: Float, a: Cell, b: Cell): Boolean =
        seamRatio(img, layers, grid, cellW, cellH, a, b) < SEAM_MAX_REL

    /**
     * Brightness of the darkest straight line running along the shared boundary of two adjacent cells,
     * relative to the block body. ≈1 inside one block, ≤ ~0.87 between two touching blocks.
     * Brightness is the mean of R, G and B, not HSV value: V saturates at 1 on light colors, which hid the
     * seam between two light blue blocks (level 19).
     *
     * The board is drawn in perspective, so a real boundary can be ~0.18 cell away from the uniform grid
     * line; a wide band is searched. What tells a (shallow) seam from the faces drawn on the blocks is
     * that it is a line: dark at the SAME offset on nearly every scan line across the boundary.
     * A seam never crosses an inner layer, so those pixels are skipped (infinitely bright).
     */
    private fun seamRatio(img: PixelImage, layers: Layers, grid: BoardRect, cellW: Float, cellH: Float, a: Cell, b: Cell): Float {
        val horizontalNeighbor = a.r == b.r
        // brightness at offset f from the boundary and position t along it (cell units)
        fun v(f: Float, t: Float): Float {
            val x: Float
            val y: Float
            if (horizontalNeighbor) {
                x = grid.left + (max(a.c, b.c) + f) * cellW
                y = grid.top + (a.r + t) * cellH
            } else {
                x = grid.left + (a.c + t) * cellW
                y = grid.top + (max(a.r, b.r) + f) * cellH
            }
            if (layers.at(x, y) != null) return Float.MAX_VALUE
            val p = img.get(x.roundToInt(), y.roundToInt())
            return (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 765f
        }
        val ts = FloatArray(SEAM_LINES) { 0.2f + 0.6f * it / (SEAM_LINES - 1) }

        // second brightest scan line per offset: dark only if all lines but one are dark there
        val steps = (SEAM_SEARCH / SEAM_STEP).roundToInt()
        val profile = FloatArray(2 * steps + 1) { k ->
            FloatArray(SEAM_LINES) { v((k - steps) * SEAM_STEP, ts[it]) }.also { it.sort() }[SEAM_LINES - 2]
        }
        // two neighboring samples must be dark, so 1-px compression fringes don't count
        val seam = (0..profile.size - 2).minOf { max(profile[it], profile[it + 1]) }

        // Body brightness = the darker side's: the pale patch painted on a block can fill one side, and
        // compared with that the plain body next to it looks like a seam (level 24).
        val body = listOf(-1, 1).mapNotNull { side ->
            val values = ts.flatMap { t -> (0..6).map { v(side * (SEAM_SEARCH + 0.04f * it), t) } }.filter { it <= 1f }.sorted()
            values.getOrNull(values.size / 2)
        }.minOrNull() ?: return 1f
        return seam / max(body, 0.01f)
    }

    /**
     * Looks for the pale `<->` (or vertical) arrow icon anywhere on the block (it is usually on one of the
     * cells, not at the centroid).
     *
     * Icon pixels are judged *relative to the block's own body color*: much less saturated than the body
     * and not darker. A fixed "white" threshold missed the cyan-tinted arrow on real phones (S≈0.47).
     * The faces have white eyes of a similar size, so each connected pixel cluster is compared with the
     * arrow's silhouette ([arrowMatch]).
     */
    private fun detectArrow(
        img: PixelImage, grid: BoardRect, cellW: Float, cellH: Float, cells: List<Cell>, color: BlockColor,
    ): AxisConstraint {
        // ---- body color (median S and V of pixels classified as the block color)
        val sat = ArrayList<Float>()
        val vals = ArrayList<Float>()
        for (cell in cells) for (i in 0 until 7) for (j in 0 until 7) {
            val x = grid.left + (cell.c + 0.15f + 0.7f * i / 6) * cellW
            val y = grid.top + (cell.r + 0.15f + 0.7f * j / 6) * cellH
            val hsv = Hsv.of(img.get(x.roundToInt(), y.roundToInt()))
            if (ColorClassifier.classify(hsv) == color) { sat += hsv.s; vals += hsv.v }
        }
        if (sat.size < 8) return AxisConstraint.FREE
        sat.sort(); vals.sort()
        val maxIconS = min(ARROW_MAX_S, sat[sat.size / 2] * ARROW_REL_S)
        val minIconV = max(ARROW_MIN_V, vals[vals.size / 2] * 0.92f)

        // ---- icon pixels over the whole block
        val cellSet = cells.toHashSet()
        val c0 = cells.minOf { it.c }
        val r0 = cells.minOf { it.r }
        val step = max(1f, cellW / 50f)
        val w = ((cells.maxOf { it.c } - c0 + 1) * cellW / step).toInt()
        val h = ((cells.maxOf { it.r } - r0 + 1) * cellH / step).toInt()
        val icon = BooleanArray(w * h) { k ->
            val dx = (k % w) * step
            val dy = (k / w) * step
            if (Cell(r0 + (dy / cellH).toInt(), c0 + (dx / cellW).toInt()) !in cellSet) return@BooleanArray false
            val hsv = Hsv.of(img.get((grid.left + c0 * cellW + dx).roundToInt(), (grid.top + r0 * cellH + dy).roundToInt()))
            hsv.s <= maxIconS && hsv.v >= minIconV
        }

        // ---- connected clusters (8-neighborhood) → best silhouette match
        var best = ARROW_MIN_MATCH
        var result = AxisConstraint.FREE
        val queue = IntArray(w * h)
        val seen = BooleanArray(w * h)
        for (start in icon.indices) {
            if (!icon[start] || seen[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start; seen[start] = true
            var minX = w; var maxX = 0; var minY = h; var maxY = 0
            while (head < tail) {
                val k = queue[head++]
                val x = k % w
                val y = k / w
                minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
                for (ny in max(0, y - 1)..min(h - 1, y + 1)) for (nx in max(0, x - 1)..min(w - 1, x + 1)) {
                    val n = ny * w + nx
                    if (icon[n] && !seen[n]) { seen[n] = true; queue[tail++] = n }
                }
            }
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            val long = max(bw * step / cellW, bh * step / cellH)
            val short = min(bw * step / cellW, bh * step / cellH)
            if (long !in ARROW_LEN || short !in ARROW_THICK || long < short * ARROW_MIN_ASPECT) continue
            val pixels = HashSet<Int>(tail * 2)
            for (i in 0 until tail) pixels += queue[i]
            val horizontal = bw >= bh
            val match = arrowMatch(bw, bh, horizontal) { x, y -> (minY + y) * w + minX + x in pixels }
            if (match > best) {
                best = match
                result = if (horizontal) AxisConstraint.HORIZONTAL else AxisConstraint.VERTICAL
            }
        }
        return result
    }

    /** Overlap (intersection / union) of a pixel cluster with the ideal `<->` silhouette stretched over its box. */
    private fun arrowMatch(bw: Int, bh: Int, horizontal: Boolean, isSet: (Int, Int) -> Boolean): Float {
        var both = 0
        var any = 0
        for (y in 0 until bh) for (x in 0 until bw) {
            val fx = (x + 0.5f) / bw
            val fy = (y + 0.5f) / bh
            val along = if (horizontal) fx else fy
            val across = abs((if (horizontal) fy else fx) - 0.5f)
            val fromTip = min(along, 1f - along)
            // triangular heads (widest at 0.28 of the length) joined by a thin shaft
            val half = if (fromTip < 0.28f) 0.10f + 0.40f * fromTip / 0.28f else 0.12f
            val ideal = across <= half
            val set = isSet(x, y)
            if (ideal && set) both++
            if (ideal || set) any++
        }
        return both.toFloat() / max(any, 1)
    }

    /**
     * A `<->` / `^v` block whose axis can never bring it to a matching gate is impossible in a real level,
     * so the arrow was misdetected (highlight, overlay remnant, …). Such blocks are made FREE again;
     * otherwise the solver would correctly – but uselessly – report the level as unsolvable.
     */
    private fun repairConstraints(blocks: List<Block>, gates: List<Gate>, rows: Int, cols: Int, warnings: MutableList<String>): List<Block> {
        val board = BoardState(rows, cols, blocks, gates)
        return blocks.map { b ->
            if (b.isFixed || b.constraint == AxisConstraint.FREE || board.canEverExit(b)) return@map b
            val relaxed = b.copy(constraint = AxisConstraint.FREE)
            if (board.canEverExit(relaxed)) {
                warnings += "Ignored ${b.constraint} arrow on block ${b.id} (${b.color.label}): no gate reachable on that axis"
                relaxed
            } else b
        }
    }

    // ------------------------------------------------------------------ 5. gates

    /**
     * Light/dark shades of green and blue are close, and gates are lit differently from blocks. When all
     * blocks have one shade and all gates the other, they are the same color in the game: use the blocks'.
     */
    private fun repairShades(gates: List<Gate>, blocks: List<Block>): List<Gate> {
        var result = gates
        for ((a, b) in SHADES) for ((shade, other) in listOf(a to b, b to a)) {
            val blocksOnlyShade = blocks.any { it.color == shade || it.inner == shade } &&
                blocks.none { it.color == other || it.inner == other }
            if (blocksOnlyShade && result.none { it.color == shade }) {
                result = result.map { if (it.color == other) it.copy(color = shade) else it }
            }
        }
        return result
    }

    /**
     * The board is a tilted plane: its side edges lean outwards towards the bottom, by the same amount on every
     * level, and lower rows are taller. On an even grid the lines in the middle are off by up to 0.1 cell (7
     * rows) … 0.3 cell (12 rows, level 30).
     */
    private class Perspective(private val outer: BoardRect, private val grid: BoardRect, imageWidth: Int) {
        private val widening = EDGE_LEAN / imageWidth
        private fun scale(y: Float) = 1 + widening * (y - (outer.top + EDGE_PIVOT * outer.height))
        private val growth = scale(grid.bottom) / scale(grid.top)

        /** Height on the screen of a point at [y] on the even grid. */
        fun y(y: Float): Float {
            val t = (y - grid.top) / grid.height
            return grid.top + grid.height * t / (growth - (growth - 1) * t)
        }

        /** Real x at height [screenY] of a point that is at [x] on the even grid. */
        fun x(x: Float, screenY: Float) = outer.centerX + (x - outer.centerX) * scale(screenY)

        /** The board seen from straight above. Pixels far from the board stay as they are. */
        fun flatten(img: PixelImage): PixelImage {
            val margin = outer.width / 16
            val rows = max(0, (outer.top - margin).toInt())..min(img.height - 1, (outer.bottom + margin).toInt())
            val cols = max(0, (outer.left - margin).toInt())..min(img.width - 1, (outer.right + margin).toInt())
            val out = img.pixels.copyOf()
            for (r in rows) {
                val y = y(r.toFloat())
                val x0 = x(0f, y)
                val step = scale(y)
                for (c in cols) out[r * img.width + c] = img.get((x0 + c * step).roundToInt(), y.roundToInt())
            }
            return PixelImage(img.width, img.height, out)
        }
    }

    /** Looks for gates on every edge between a board cell and the outside, also inside notches and holes. */
    private fun detectGates(
        img: PixelImage, grid: BoardRect, cellW: Float, cellH: Float, colors: List<List<BlockColor>>,
    ): List<Gate> {
        val rows = colors.size
        val cols = colors[0].size
        fun onBoard(r: Int, c: Int) = r in 0 until rows && c in 0 until cols && colors[r][c] != BlockColor.WALL
        val gates = mutableListOf<Gate>()
        for (edge in Edge.entries) {
            val n = if (edge.isHorizontalEdge) cols else rows
            for (line in 0 until if (edge.isHorizontalEdge) rows else cols) {
                val atBorder = line == Gate(edge, 0, 1, BlockColor.RED).lastLine(rows, cols)
                val colorsAlong = (0 until n).map { idx ->
                    val r = if (edge.isHorizontalEdge) line else idx
                    val c = if (edge.isHorizontalEdge) idx else line
                    if (!onBoard(r, c) || onBoard(r + edge.dr, c + edge.dc)) null
                    else classifyFrame(img, grid, cellW, cellH, edge, idx, line, atBorder)
                }
                var i = 0
                while (i < n) {
                    val col = colorsAlong[i]
                    if (col == null) { i++; continue }
                    var j = i
                    while (j + 1 < n && colorsAlong[j + 1] == col) j++
                    gates += Gate(edge, i, j - i + 1, col, if (atBorder) Gate.BORDER else line)
                    i = j + 1
                }
            }
        }
        return gates
    }

    /**
     * Color of the frame strip next to board cell [idx] of row/column [line] on its [edge] side, or null if
     * plain wood.
     */
    private fun classifyFrame(
        img: PixelImage, grid: BoardRect, cellW: Float, cellH: Float, edge: Edge, idx: Int, line: Int, atBorder: Boolean,
    ): BlockColor? {
        val votes = IntArray(BlockColor.entries.size)
        var total = 0
        val alongSamples = 9
        val acrossSamples = 4
        for (a in 0 until alongSamples) {
            val along = idx + 0.2f + 0.6f * a / (alongSamples - 1)
            for (b in 0 until acrossSamples) {
                val t = b / (acrossSamples - 1f)
                // Cells between board edge and sample. Blocks in the middle of the board stick out up to ~0.17
                // over the grid line (level 20: light blue "gate" above a light blue block); gates reach 0.35.
                val beyond = when {
                    !atBorder -> 0.19f + 0.14f * t
                    edge.isHorizontalEdge -> frameRatio * (0.25f + 0.5f * t)
                    else -> frameRatio - (0.12f + 0.20f * t)
                }
                val gridX: Float
                val y: Float
                if (edge.isHorizontalEdge) {
                    y = grid.top + (if (edge == Edge.TOP) line - beyond else line + 1 + beyond) * cellH
                    gridX = grid.left + along * cellW
                } else {
                    y = grid.top + along * cellH
                    gridX = grid.left + (if (edge == Edge.LEFT) line - beyond else line + 1 + beyond) * cellW
                }
                val c = ColorClassifier.classify(img.get(gridX.roundToInt(), y.roundToInt())) ?: continue
                votes[c.ordinal]++
                total++
            }
        }
        if (total == 0) return null
        // Gates are strongly shaded: an orange gate looks partly yellow at its rim and a light green one
        // partly dark green in the shadow, but hardly ever the other way round. So a minority is enough.
        fun resolve(color: BlockColor, lookalike: BlockColor) {
            val sum = votes[color.ordinal] + votes[lookalike.ordinal]
            val wins = votes[color.ordinal] >= GATE_MINORITY * sum
            votes[color.ordinal] = if (wins) sum else 0
            votes[lookalike.ordinal] = if (wins) 0 else sum
        }
        resolve(BlockColor.ORANGE, BlockColor.YELLOW)       // orange gates ≥ 38% orange, yellow ones ≤ 16%
        resolve(BlockColor.LIGHT_GREEN, BlockColor.DARK_GREEN) // light gates ≥ 40% light, dark ones ≤ 20%
        val best = votes.indices.maxBy { votes[it] }
        val color = BlockColor.entries[best]
        val share = votes[best].toFloat() / (alongSamples * acrossSamples)
        return if (color.isBlockColor && share >= 0.4f) color else null
    }

    companion object {
        /** Wooden frame thickness relative to a cell (measured on the reference screenshot ≈ 0.39). */
        const val FRAME_RATIO = 0.39f

        /** Both board outlines must agree this well (share of the image width; a cell is ≥ 0.1). */
        private const val RECT_TOLERANCE = 0.02f

        // Perspective of the side edges: slope = EDGE_LEAN · halfBoardWidth / imageWidth; the detected
        // rectangle touches the real edge at EDGE_PIVOT of the height (60% column rule in findBoardRect).
        private const val EDGE_LEAN = 0.081f
        const val EDGE_PIVOT = 0.4f
        private const val MIN_CONFIDENCE = 0.5f     // boards ≥ 0.9 (0.65 with a missed gate), "time up" popup 0.31
        private const val GATE_MINORITY = 0.27f
        const val MIN_N = 4
        const val MAX_N = 12
        const val DEFAULT_N = 6

        /** Correct grids measure ≥ 0.98; level 10 (6x6) read as 7x8 gives 0.87. */
        private const val MIN_SQUARENESS = 0.93f

        // cells outside a notched board
        private const val FLOOR_MIN_S = 0.54f       // floor S ≈ 0.60, frame wood ≈ 0.47
        private const val WALL_MIN_SHARE = 0.35f    // board cells ≤ 0.12, cells outside ≥ 0.65 (with a gate)

        // inner layers of two-layer blocks
        private const val LAYER_RES = 24            // samples per cell
        private const val LAYER_RING = 3            // samples outside the shape (margin to the block edge ≈ 4.6)
        private const val LAYER_MIN_AREA = 0.2f     // cell²
        private const val LAYER_MIN_ENCLOSED = 0.85f
        private val LAYER_SCALE = 0.48f..0.74f      // measured 0.60-0.62
        private const val LAYER_SLACK = 0.1f        // cells (perspective shifts blocks a little)

        // seam between touching same-colored blocks
        private const val SEAM_LINES = 7
        private const val SEAM_MAX_REL = 0.92f    // phone screenshots at 5 sizes: seams ≤ 0.87, block interiors ≥ 0.97
        private const val SEAM_SEARCH = 0.26f       // how far from the grid line a boundary may be (cells)
        private const val SEAM_STEP = 0.02f

        // arrow icon detection (sizes in cell units)
        private const val ARROW_MAX_S = 0.58f       // icon saturation never above this…
        private const val ARROW_REL_S = 0.62f       // …and well below the block body's saturation
        private const val ARROW_MIN_V = 0.78f
        private val ARROW_LEN = 0.3f..0.65f         // measured 0.47 x 0.24
        private val ARROW_THICK = 0.12f..0.36f
        private const val ARROW_MIN_ASPECT = 1.4f
        private const val ARROW_MIN_MATCH = 0.66f   // silhouette overlap: arrows ≥ 0.77, eyes ≤ 0.55
        private val SHADES = listOf(
            BlockColor.DARK_GREEN to BlockColor.LIGHT_GREEN,
            BlockColor.BLUE to BlockColor.LIGHT_BLUE,
        )
        private val NEIGHBORS = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)

        fun colorDistance(a: Int, b: Int): Float {
            val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
            val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
            val db = (a and 0xFF) - (b and 0xFF)
            return kotlin.math.sqrt((dr * dr + dg * dg + db * db).toFloat())
        }
    }
}
