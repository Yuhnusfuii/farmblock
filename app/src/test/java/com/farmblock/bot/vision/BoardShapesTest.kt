package com.farmblock.bot.vision

import com.farmblock.bot.solver.Block
import com.farmblock.bot.solver.BlockColor
import com.farmblock.bot.solver.BlockColor.*
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Cell
import com.farmblock.bot.solver.Edge
import com.farmblock.bot.solver.Gate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Board outlines that have not been seen in the game yet: mirrored phone screenshots and simple drawings
 * (same perspective, frame and gate geometry and colors as level 23) with notches, holes and inner gates.
 */
class BoardShapesTest {

    private fun loadDoc(name: String): PixelImage? {
        val file = listOf(File("../docs/$name"), File("docs/$name")).firstOrNull { it.exists() } ?: return null
        val img = Class.forName("javax.imageio.ImageIO").getMethod("read", File::class.java).invoke(null, file)
        val int = Int::class.java
        val w = img.javaClass.getMethod("getWidth").invoke(img) as Int
        val h = img.javaClass.getMethod("getHeight").invoke(img) as Int
        val px = img.javaClass.getMethod("getRGB", int, int, int, int, IntArray::class.java, int, int)
            .invoke(img, 0, 0, w, h, null, 0, w) as IntArray
        return PixelImage(w, h, px)
    }

    private fun mirrored(b: BoardState): BoardState = BoardState(
        b.rows, b.cols,
        b.blocks.map { it.copy(cells = it.cells.map { c -> Cell(c.r, b.cols - 1 - c.c) }) },
        b.gates.map { g ->
            when (g.edge) {
                Edge.TOP, Edge.BOTTOM -> g.copy(startIdx = b.cols - g.endExclusive)
                Edge.LEFT, Edge.RIGHT -> g.copy(
                    edge = if (g.edge == Edge.LEFT) Edge.RIGHT else Edge.LEFT,
                    line = if (g.line == Gate.BORDER) Gate.BORDER else b.cols - 1 - g.line,
                )
            }
        },
    )

    @Test
    fun mirroredScreenshotsGiveMirroredBoards() {
        for (name in listOf(
            "bug_level30_big_ice_board", "bug_level27_wide_gates", "bug_level24_notch_top", "bug_level23_diamond_board", "bug_level20_notched_board", "bug_level19_layers_greens",
            "bug_level15_layered_blocks", "bug_level14_colors_arrows", "bug_level13_touching_blocks", "bug_level10_colors",
        )) {
            val img = loadDoc("$name.jpg") ?: continue
            val expected = mirrored(BoardDetector().detect(img)!!.boardState)
            val flipped = PixelImage(img.width, img.height, IntArray(img.pixels.size) { i ->
                img.pixels[i - i % img.width + img.width - 1 - i % img.width]
            })
            val got = BoardDetector().detect(flipped)!!.boardState
            assertTrue("$name\n${got.toAscii()}", got.sameLayoutAs(expected))
            assertEquals(name, expected.gates.toSet(), got.gates.toSet())
        }
    }

    /** The outline and the grid size must still be found when nearly all blocks of level 23 are gone. */
    @Test
    fun diamondBoardWithOneBlockLeft() {
        val img = loadDoc("bug_level23_diamond_board.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val d = BoardDetector().detect(img!!)!!
        val px = img.pixels.copyOf()
        val w = d.cellWidth.toInt()
        val h = d.cellHeight.toInt()
        fun x0(c: Int) = (d.gridRect.left + c * d.cellWidth).toInt()
        fun y0(r: Int) = (d.gridRect.top + r * d.cellHeight).toInt()
        for (b in d.boardState.blocks) if (!b.isFixed && b.color != BLUE) for (cell in b.cells) {
            for (y in 0..h) for (x in 0..w) {
                px[(y0(cell.r) + y) * img.width + x0(cell.c) + x] = img.get(x0(2) + x, y0(3) + y.coerceIn(8, h - 8))
            }
        }
        val got = BoardDetector().detect(PixelImage(img.width, img.height, px))!!.boardState
        assertEquals("XX..XX\nX....X\n......\nX....X\nXBB..X\n......\nX....X\nXX..XX", got.toAscii())
        assertEquals(d.boardState.gates.toSet(), got.gates.toSet())
    }

    // ---------------------------------------------------------------- drawn boards

    private val rgb = mapOf(
        RED to 0xC52525, ORANGE to 0xFF8020, YELLOW to 0xFBC326, BLUE to 0x213DCC,
        PINK to 0xEA58E7, CYAN to 0x19E4B7, GRAY_STONE to 0x5E7994,
    )
    private val letters = mapOf(
        'R' to RED, 'O' to ORANGE, 'Y' to YELLOW, 'B' to BLUE, 'P' to PINK, 'C' to CYAN, '#' to GRAY_STONE,
    )

    private fun draw(map: List<String>, gates: List<Gate>): PixelImage {
        val rows = map.size
        val cols = map[0].length
        val w = 900
        val h = 2000
        val f = BoardDetector.FRAME_RATIO
        val cell = minOf(804f / (cols + 2 * f), 1150f / (rows + 2 * f))
        val left = (w - cols * cell) / 2
        val top = 1000 - rows * cell / 2
        val px = IntArray(w * h) { i -> if ((i / 7 + i / w / 5) % 11 == 0) 0xFF5F6D2F.toInt() else 0xFF677538.toInt() }

        // The game's perspective: lower rows are wider and taller.
        val widening = 0.081f / w
        fun scale(y: Float) = 1 + widening * (y - (top - f * cell + 0.4f * (rows + 2 * f) * cell))
        val growth = scale(top + rows * cell) / scale(top)
        fun y(r: Float): Int {
            // the outer frame is equally thick at the top and at the bottom (measured: 0.38-0.43 cell)
            if (r < 0 || r > rows) return (top + r * cell).toInt()
            val t = r / rows
            return (top + rows * cell * t / (growth - (growth - 1) * t)).toInt()
        }

        // fills a rectangle given in grid units
        fun fill(r0: Float, c0: Float, r1: Float, c1: Float, color: Int) {
            for (y in y(r0) until y(r1)) {
                fun x(c: Float) = (w / 2f + (left + c * cell - w / 2f) * scale(y.toFloat())).toInt()
                for (x in x(c0) until x(c1)) px[y * w + x] = 0xFF000000.toInt() or color
            }
        }
        fun each(action: (Int, Int, Char) -> Unit) {
            for (r in 0 until rows) for (c in 0 until cols) if (map[r][c] != 'X') action(r, c, map[r][c])
        }
        each { r, c, _ -> fill(r - f, c - f, r + 1 + f, c + 1 + f, 0x966650) }
        for (g in gates) {
            val l = g.lastLine(rows, cols)
            val a = g.startIdx.toFloat()
            val b = g.endExclusive.toFloat()
            val color = rgb.getValue(g.color)
            when (g.edge) {
                Edge.TOP -> fill(l - 0.35f, a, l.toFloat(), b, color)
                Edge.BOTTOM -> fill(l + 1f, a, l + 1.33f, b, color)
                Edge.LEFT -> fill(a, l - 0.35f, b, l.toFloat(), color)
                Edge.RIGHT -> fill(a, l + 1f, b, l + 1.33f, color)
            }
        }
        each { r, c, _ ->
            fill(r.toFloat(), c.toFloat(), r + 1f, c + 1f, 0x6B432C)
            fill(r + 0.02f, c + 0.02f, r + 0.98f, c + 0.98f, 0x7F5034)
        }
        each { r, c, ch ->
            val color = rgb[letters[ch]] ?: return@each
            fun same(rr: Int, cc: Int) = map.getOrNull(rr)?.getOrNull(cc) == ch
            // blocks are tall: they cover a bit of what is above them, their front side is darker
            val up = if (same(r - 1, c)) 0f else 0.1f
            fill(r - up, c + (if (same(r, c - 1)) 0f else 0.02f), r + 1f, c + (if (same(r, c + 1)) 1f else 0.98f), color)
            if (!same(r + 1, c)) fill(r + 0.9f, c.toFloat() + 0.02f, r + 1f, c + 0.98f, (color shr 1) and 0x7F7F7F)
        }
        return PixelImage(w, h, px)
    }

    private fun check(name: String, map: List<String>, gates: List<Gate>) {
        val d = BoardDetector().detect(draw(map, gates))
        assertTrue("$name: no board found", d != null)
        val got = d!!.boardState
        assertEquals("$name (${got.cols}x${got.rows})", map.joinToString("\n"), got.toAscii())
        assertEquals(name, gates.toSet(), got.gates.toSet())
    }

    @Test
    fun boardWithHoleAndGatesAroundIt() = check(
        "hole", listOf(
            "RR..YY",
            "......",
            "..XX..",
            "B.XX.P",
            "......",
            "CC..OO",
        ),
        listOf(
            Gate(Edge.BOTTOM, 2, 2, RED, line = 1), Gate(Edge.TOP, 2, 2, CYAN, line = 4),
            Gate(Edge.RIGHT, 2, 2, BLUE, line = 1), Gate(Edge.LEFT, 2, 2, PINK, line = 4),
            Gate(Edge.TOP, 4, 2, YELLOW), Gate(Edge.BOTTOM, 0, 2, ORANGE),
        ),
    )

    @Test
    fun uShapedBoard() = check(
        "U", listOf(
            "RRXXX.B",
            "..XXX.B",
            "..XXX..",
            "..XXX..",
            "..XXX..",
            ".......",
            "YY..#..",
            "....#PP",
        ),
        listOf(
            Gate(Edge.TOP, 2, 3, PINK, line = 5), Gate(Edge.TOP, 0, 2, YELLOW),
            Gate(Edge.RIGHT, 1, 3, BLUE, line = 1), Gate(Edge.LEFT, 2, 2, RED, line = 5),
        ),
    )

    @Test
    fun lShapedBoard() = check(
        "L", listOf(
            "RR.XXX",
            "...XXX",
            ".C.XXX",
            ".C.XXX",
            "......",
            "..YY..",
            "BB....",
        ),
        listOf(
            Gate(Edge.RIGHT, 0, 2, RED, line = 2), Gate(Edge.TOP, 4, 2, YELLOW, line = 4),
            Gate(Edge.TOP, 1, 1, CYAN), Gate(Edge.RIGHT, 5, 2, BLUE),
        ),
    )

    @Test
    fun plusShapedBoard() = check(
        "plus", listOf(
            "XX..XX",
            "XXRRXX",
            "......",
            ".BB...",
            "XX..XX",
            "XXYYXX",
        ),
        listOf(
            Gate(Edge.BOTTOM, 0, 2, RED, line = 3), Gate(Edge.TOP, 4, 2, YELLOW, line = 2),
            Gate(Edge.LEFT, 4, 2, BLUE, line = 2), Gate(Edge.TOP, 2, 2, YELLOW),
        ),
    )

    @Test
    fun stairsAndSingleCellNotches() = check(
        "stairs", listOf(
            "XXX..RR",
            "XX.....",
            "X...BB.",
            ".......",
            "...X...",
            "YY....X",
            "Y....XX",
            "...PXXX",
        ),
        listOf(
            Gate(Edge.TOP, 3, 2, BLUE), Gate(Edge.LEFT, 3, 3, YELLOW), Gate(Edge.RIGHT, 4, 1, PINK, line = 2),
            Gate(Edge.BOTTOM, 5, 1, RED, line = 5),
        ),
    )

    @Test
    fun plainBoardsOfAllUsualSizes() {
        val gates = listOf(Gate(Edge.TOP, 0, 2, RED), Gate(Edge.LEFT, 1, 2, BLUE))
        for (rows in 5..11) for (cols in 4..8) {
            if (rows < cols) continue
            val map = List(rows) { r ->
                String(CharArray(cols) { c -> if (r == 0 && c < 2) 'R' else if (r in 2..3 && c == cols - 1) 'B' else if (r == rows - 1 && c == 1) '#' else '.' })
            }
            check("${cols}x$rows", map, gates)
        }
    }
}
