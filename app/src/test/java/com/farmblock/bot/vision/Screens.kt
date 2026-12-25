package com.farmblock.bot.vision

import com.farmblock.bot.solver.BlockColor
import com.farmblock.bot.solver.BoardState
import java.io.File

/** Phone screenshots from docs/ and edited versions of them. */
object Screens {
    /** [img] (showing [d]) with its blocks moved to where they are in [state]. */
    fun render(img: PixelImage, d: DetectedBoard, state: BoardState): PixelImage {
        val g = d.gridRect
        val cw = d.cellWidth
        val px = img.pixels.copyOf()
        fun x(c: Float, y: Int): Int = d.columnX(c, y.toFloat()).toInt()
        fun yOf(r: Float) = d.toScreen(r.toDouble(), 0.0).second
        fun rows(r: Float, height: Float) = yOf(r).toInt()..yOf(r + height).toInt()

        val before = d.boardState.blocks.filter { !it.isFixed }
        // broken ice is replaced by floor, too; the block that was in it is drawn below
        fun ice(b: BoardState) = b.blocks.filter { it.color == BlockColor.ICE }.flatMap { it.cells }.toSet()
        for (c in before.flatMap { it.cells } + (ice(d.boardState) - ice(state))) for (y in rows(c.r - 0.06f, 1.08f)) if (y >= g.top) {
            for (xx in x(maxOf(c.c - 0.02f, 0f), y)..x(minOf(c.c + 1.02f, state.cols.toFloat()), y)) px[y * img.width + xx] = 0xFF7F5034.toInt()
        }
        for (b in state.blocks) if (!b.isFixed) {
            val thawed = before.none { it.id == b.id }
            val old = before.firstOrNull { it.id == b.id } ?: b
            val peeled = thawed || (old.inner != null && b.inner == null)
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

    fun loadDoc(name: String): PixelImage? {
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
