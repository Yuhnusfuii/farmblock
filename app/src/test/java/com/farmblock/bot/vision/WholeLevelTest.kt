package com.farmblock.bot.vision

import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.PuzzleSolver
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Plays whole solutions on phone screenshots: block pictures are moved around in the image, and every board on
 * the way must be read correctly by [BoardDetector.follow]. A single misread board costs the bot its plan.
 */
class WholeLevelTest {

    @Test fun level13() = play("bug_level13_touching_blocks")
    @Test fun level14() = play("bug_level14_colors_arrows")
    @Test fun level15() = play("bug_level15_layered_blocks")
    @Test fun level19() = play("bug_level19_layers_greens")
    @Test fun level20() = play("bug_level20_notched_board")
    @Test fun level23() = play("bug_level23_diamond_board")
    @Test fun level24() = play("bug_level24_notch_top")

    private fun play(name: String) {
        val img = loadDoc("$name.jpg") ?: return
        val detector = BoardDetector()
        val start = detector.detect(img)!!
        val moves = PuzzleSolver(improveMs = 300).solve(start.boardState).moves
        assertTrue(name, moves.isNotEmpty())
        var state = start.boardState
        moves.forEachIndexed { k, move ->
            state = state.apply(move)
            val screen = render(img, start, state)
            val got = detector.follow(screen, start).boardState
            assertTrue("$name: no ice in this level", !got.hasIce)
            assertTrue("$name after ${k + 1} $move, expected\n${state.toAscii()}\ngot\n${got.toAscii()}", got.sameCellColorsAs(state))
            if (k % 10 == 0) {
                val full = detector.detectExact(screen, state.rows, state.cols)!!.boardState
                assertTrue("$name full detection after ${k + 1}\n${full.toAscii()}", full.sameCellColorsAs(state))
            }
        }
    }

    /** [img] (showing [d]) with its blocks moved to where they are in [state]. */
    private fun render(img: PixelImage, d: DetectedBoard, state: BoardState): PixelImage {
        val g = d.gridRect
        val cw = d.cellWidth
        val ch = d.cellHeight
        val outer = d.boardRect
        val px = img.pixels.copyOf()
        val lean = 0.081f * (outer.width / 2) / img.width
        // image x of grid column c at height y (perspective)
        fun x(c: Float, y: Int): Int {
            val spread = lean * (y - (outer.top + 0.4f * outer.height))
            return (outer.centerX + (g.left + c * cw - outer.centerX) * (1 + 2 * spread / outer.width)).toInt()
        }
        // image y of grid row r: lower rows are taller, so lines in the middle are up to ~0.1 cell (7 rows) higher
        val n = state.rows
        val bend = 0.1f * n * n / 49f
        fun yOf(r: Float) = g.top + (r - bend * 4 * r * (n - r) / (n * n)) * ch
        fun rows(r: Float, height: Float) = yOf(r).toInt()..yOf(r + height).toInt()

        val before = d.boardState.blocks.filter { !it.isFixed }
        for (b in before) for (c in b.cells) for (y in rows(c.r - 0.06f, 1.08f)) if (y >= g.top) {
            for (xx in x(maxOf(c.c - 0.02f, 0f), y)..x(minOf(c.c + 1.02f, state.cols.toFloat()), y)) px[y * img.width + xx] = 0xFF7F5034.toInt()
        }
        for (b in state.blocks) if (!b.isFixed) {
            val old = before.first { it.id == b.id }
            val peeled = old.inner != null && b.inner == null
            for (c in b.cells.sortedBy { it.r }) for (y in rows(c.r - 0.04f, 1.02f)) {
                val fy = (y - yOf(c.r.toFloat())) / (yOf(c.r + 1f) - yOf(c.r.toFloat())) // 0..1 inside the cell
                val oldY = yOf(c.r + fy - (b.minR - old.minR)).toInt()
                val steps = (cw * 2).toInt()
                for (k in 0 until steps) {
                    val u = c.c + k / steps.toFloat()
                    val at = y * img.width + x(u, y)
                    if (!peeled) { px[at] = img.get(x(u - (b.minC - old.minC), oldY), oldY); continue }
                    // there is no picture of the inner block: draw it plain with dark edges
                    fun mine(r: Int, cc: Int) = b.cells.any { it.r == r && it.c == cc }
                    val fx = u - c.c
                    val rim = (fx < 0.03f && !mine(c.r, c.c - 1)) || (fx > 0.97f && !mine(c.r, c.c + 1)) ||
                        (fy < -0.01f && !mine(c.r - 1, c.c)) || (fy > 0.92f && !mine(c.r + 1, c.c))
                    val color = b.color.argb
                    px[at] = if (rim) 0xFF000000.toInt() or ((color shr 1) and 0x7F7F7F) else color
                }
            }
        }
        return PixelImage(img.width, img.height, px)
    }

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
}
