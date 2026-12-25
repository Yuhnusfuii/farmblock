package com.farmblock.bot.service

import com.farmblock.bot.solver.Block
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Edge
import com.farmblock.bot.solver.Move
import com.farmblock.bot.vision.BoardDetector
import com.farmblock.bot.vision.BoardRect
import com.farmblock.bot.vision.DetectedBoard
import com.farmblock.bot.vision.GridSpec
import com.farmblock.bot.vision.PixelImage
import com.farmblock.bot.vision.Screens
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * The real [BotEngine] plays whole levels on a simulated game: a block follows the finger with some lag, slides
 * along what it bumps into, snaps to the nearest cell when released and leaves through its gate. The physics is
 * a guess at how the game behaves; the pictures are edited phone screenshots.
 */
class BotEngineTest {

    private class Game(private val img: PixelImage, private val truth: DetectedBoard, private val trouble: java.util.Random? = null) : BotEngine.Device {
        var board = truth.boardState
        private var shown = board
        private var shownFrom = 0L
        private var previous = board
        private var clock = 0L
        private var lastShot = -1000L
        var drags = 0
        /** Frozen blocks: how many others still have to leave, and what is inside. */
        val ice = HashMap<Int, Int>()
        val hidden = HashMap<Int, com.farmblock.bot.solver.BlockColor>()

        fun freeze(blocks: List<Block>, counts: List<Int>, colors: List<com.farmblock.bot.solver.BlockColor>) {
            board = board.copy(blocks = board.blocks.filter { it.color != com.farmblock.bot.solver.BlockColor.ICE } + blocks)
            blocks.forEachIndexed { k, b -> ice[b.id] = counts[k]; hidden[b.id] = colors[k] }
            shown = board
            previous = board
        }

        private fun oneLeft() {
            for (id in ice.keys.toList()) if (ice.merge(id, -1, Int::plus) == 0) {
                board = board.copy(blocks = board.blocks.map { if (it.id == id) it.copy(color = hidden.getValue(id), isFixed = false) else it })
                ice -= id
            }
        }

        /** A popup covers the board from this time on. */
        var popup: PixelImage? = null
        var popupAt = Long.MAX_VALUE

        override fun now() = clock
        override suspend fun pause(ms: Long) { clock += ms }

        override suspend fun screenshot(): PixelImage {
            clock = maxOf(clock + 40, lastShot + 333)
            lastShot = clock
            clock += 60 // copying and reading it
            if (clock >= popupAt) return popup!!
            return Screens.render(img, truth, if (clock >= shownFrom) shown else previous)
        }

        /** Inverse of [DetectedBoard.toScreen]: board coordinates (row, column) of a screen point. */
        private fun toBoard(x: Float, y: Float): Pair<Double, Double> {
            var lo = -3.0
            var hi = board.rows + 3.0
            repeat(30) { val mid = (lo + hi) / 2; if (truth.toScreen(mid, 0.0).second < y) lo = mid else hi = mid }
            val left = truth.toScreen(lo, 0.0).first
            val right = truth.toScreen(lo, 1.0).first
            return lo to ((x - left) / (right - left)).toDouble()
        }

        override suspend fun drag(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
            drags++
            val shape = DragShape.of(points, durationMs, img.width.toFloat(), img.height.toFloat())
            clock += 50 + shape.durationMs
            if (clock >= popupAt) return true
            previous = shown
            val (r0, c0) = toBoard(shape.line[0].first, shape.line[0].second)
            val block = board.blocks.firstOrNull { b -> !b.isFixed && b.cells.any { it.r == kotlin.math.floor(r0).toInt() && it.c == kotlin.math.floor(c0).toInt() } }
            if (trouble != null && trouble.nextInt(12) == 0) return true // the game missed it
            if (block != null) follow(block, shape, r0, c0)
            if (trouble != null && trouble.nextInt(12) == 0 && block != null) nudge(block.id)
            shown = board
            shownFrom = clock + 250
            return true
        }

        private fun others(b: Block) = board.blocks.filter { it.id != b.id }.flatMap { it.cells }.toSet()

        private fun follow(b: Block, shape: DragShape, r0: Double, c0: Double) {
            val taken = others(b)
            var dr = 0.0
            var dc = 0.0
            fun fits(r: Double, c: Double) = b.cells.all { cell ->
                val eps = 0.06 // colliders are a little smaller than the cells
                listOf(cell.r + r + eps, cell.r + r + 1 - eps).all { rr ->
                    listOf(cell.c + c + eps, cell.c + c + 1 - eps).all { cc ->
                        val at = com.farmblock.bot.solver.Cell(kotlin.math.floor(rr).toInt(), kotlin.math.floor(cc).toInt())
                        board.inBounds(at) && at !in taken
                    }
                }
            }
            fun leaves(e: Edge): Boolean {
                if (!b.constraint.allows(e.dr, e.dc)) return false
                val at = b.translated(dr.roundToInt(), dc.roundToInt())
                val aligned = if (e.isHorizontalEdge) abs(dc - dc.roundToInt()) < 0.25 else abs(dr - dr.roundToInt()) < 0.25
                return aligned && at.cells.all { board.inBounds(it) && it !in taken } &&
                    com.farmblock.bot.solver.Plans.canPlay(board.copy(blocks = board.blocks.map { if (it.id == b.id) at else it }), Move(b.id, 0, 0, e)) &&
                    at.cells.any { cell -> (if (e.isHorizontalEdge) cell.r else cell.c) == board.exitLine(at, e) }
            }
            // finger positions every 8 ms
            val total = shape.line.zipWithNext().sumOf { (a, z) -> hypot(z.first - a.first, z.second - a.second).toDouble() }
            val frames = (shape.durationMs / 8).toInt()
            var leg = 0
            var before = 0.0
            for (f in 1..frames) {
                val want = total * f / frames
                fun len(k: Int) = hypot(shape.line[k + 1].first - shape.line[k].first, shape.line[k + 1].second - shape.line[k].second).toDouble()
                while (leg < shape.line.size - 2 && before + len(leg) < want) { before += len(leg); leg++ }
                val t = ((want - before) / len(leg).coerceAtLeast(1e-6)).coerceIn(0.0, 1.0).toFloat()
                val (a, z) = shape.line[leg] to shape.line[leg + 1]
                val (r, c) = toBoard(a.first + (z.first - a.first) * t, a.second + (z.second - a.second) * t)
                val goalR = if (b.constraint.allows(1, 0)) r - r0 else 0.0
                val goalC = if (b.constraint.allows(0, 1)) c - c0 else 0.0
                val stepR = (goalR - dr) * 0.35 // lag
                val stepC = (goalC - dc) * 0.35
                repeat(20) {
                    if (fits(dr + stepR / 20, dc)) dr += stepR / 20
                    if (fits(dr, dc + stepC / 20)) dc += stepC / 20
                }
                val out = Edge.entries.firstOrNull { e -> (goalR - dr) * e.dr + (goalC - dc) * e.dc > 0.4 && leaves(e) }
                if (out != null) {
                    board = board.apply(Move(b.id, dr.roundToInt(), dc.roundToInt())).let { it.apply(Move(b.id, 0, 0, out)) }
                    oneLeft()
                    return
                }
            }
            board = board.apply(Move(b.id, dr.roundToInt(), dc.roundToInt()))
        }

        /** The block ends up one cell away from where it should be. */
        private fun nudge(id: Int) {
            val b = board.block(id) ?: return
            val e = Edge.entries.firstOrNull { e -> com.farmblock.bot.solver.Plans.canPlay(board, Move(b.id, e.dr, e.dc)) } ?: return
            board = board.apply(Move(b.id, e.dr, e.dc))
        }
    }

    private object Settings : BotEngine.Tuning {
        override val gridSpec = GridSpec.AUTO
        override val dragDurationMs = 250L
        override val stepDelayMs = 100L
    }

    private class Log : BotEngine.Ui {
        val lines = ArrayList<String>()
        override fun status(text: String) { lines += text }
        override fun board(detected: DetectedBoard?, state: BoardState?, next: Move?) = Unit
        override suspend fun beforeCapture(area: BoardRect?) = Unit
        override suspend fun afterCapture() = Unit
    }

    private fun play(name: String, trouble: java.util.Random? = null, setUp: (Game) -> Unit = {}): Pair<Game, Log> {
        val img = Screens.loadDoc("$name.jpg")!!
        val game = Game(img, BoardDetector().detect(img)!!, trouble).also(setUp)
        val log = Log()
        runBlocking { BotEngine(Settings, log, { game }).autoSolve() }
        println("SIM $name: ${game.drags} drags, ${game.now() / 1000} s without solving, solved=${game.board.isSolved}, re-solved ${log.lines.count { "🔁" in it }}x, ${log.lines.last()}")
        return game to log
    }

    private fun assertWins(name: String) {
        val (game, log) = play(name)
        assertTrue(log.lines.takeLast(8).joinToString("\n"), game.board.isSolved)
        assertEquals("no re-solving", 0, log.lines.count { "🔁" in it })
        assertEquals("no retries", 0, log.lines.count { "⚠" in it })
    }

    @Test fun winsLevel13() = assertWins("bug_level13_touching_blocks")
    @Test fun winsLevel14() = assertWins("bug_level14_colors_arrows")
    @Test fun winsLevel15() = assertWins("bug_level15_layered_blocks")
    @Test fun winsLevel20() = assertWins("bug_level20_notched_board")
    @Test fun winsLevel23() = assertWins("bug_level23_diamond_board")
    @Test fun winsLevel24() = assertWins("bug_level24_notch_top")
    @Test fun winsLevel27() = assertWins("bug_level27_wide_gates")

    /** Level 30: the largest board so far with ice that breaks after 1, 2 and 15 exits (colors inside made up,
     * but the two L shapes only fit through the light blue and purple gates). */
    @Test
    fun winsLevel30WhileTheIceBreaks() {
        val ice = com.farmblock.bot.solver.BlockColor.ICE
        fun cells(vararg rc: Int) = rc.map { com.farmblock.bot.solver.Cell(it / 10, it % 10) }
        val frozen = listOf(
            Block(101, ice, cells(23, 24, 33, 34), isFixed = true), Block(102, ice, cells(43, 51, 52, 53), isFixed = true),
            Block(103, ice, cells(64, 65, 66, 74), isFixed = true),
        )
        val c = com.farmblock.bot.solver.BlockColor.entries.associateBy { it.name }
        for (colors in listOf(listOf("RED", "LIGHT_BLUE", "PURPLE"), listOf("YELLOW", "LIGHT_BLUE", "PURPLE"))) {
            val began = System.nanoTime()
            val (game, log) = play("bug_level30_big_ice_board") { it.freeze(frozen, listOf(15, 1, 2), colors.map(c::getValue)) }
            println("SIM30 $colors real ${(System.nanoTime() - began) / 1_000_000_000} s; " + log.lines.filter { "🧊" in it || "🔁" in it || "ms)" in it || "❌" in it }.joinToString(" / "))
            assertTrue(log.lines.takeLast(10).joinToString("\n") + "\n" + game.board.toAscii(), game.board.isSolved)
        }
    }

    @Test
    fun winsInSpiteOfMissedAndInaccurateDrags() {
        for (seed in 1L..4L) {
            val (game, log) = play("bug_level27_wide_gates", java.util.Random(seed))
            assertTrue("seed $seed\n" + log.lines.takeLast(12).joinToString("\n"), game.board.isSolved)
        }
    }

    /** When the time is up the bot must stop and keep its hands off the popup (it has "buy" buttons). */
    @Test
    fun stopsAtThePopup() {
        val (game, log) = play("bug_level27_wide_gates") { it.popup = Screens.loadDoc("popup_time_up.jpg"); it.popupAt = 9_000 }
        assertTrue(log.lines.last(), "not visible" in log.lines.last())
        val before = game.drags
        val again = Log()
        runBlocking { BotEngine(Settings, again, { game }).autoSolve() }
        assertTrue(again.lines.last(), "not found" in again.lines.last())
        assertEquals(before, game.drags)
    }
}
