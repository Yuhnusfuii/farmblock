package com.farmblock.bot.vision

import com.farmblock.bot.solver.AxisConstraint
import com.farmblock.bot.solver.BlockColor
import com.farmblock.bot.solver.Cell
import com.farmblock.bot.solver.Edge
import com.farmblock.bot.solver.Gate
import com.farmblock.bot.solver.PuzzleSolver
import com.farmblock.bot.solver.SampleLevels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Runs the real detector on docs/reference_level9.jpg (loaded with ImageIO on the JVM). */
class BoardDetectorTest {

    private fun loadReference(): PixelImage? = loadDoc("reference_level9.jpg")

    private fun loadDoc(name: String): PixelImage? {
        val file = listOf(File("../docs/$name"), File("docs/$name")).firstOrNull { it.exists() }
            ?: return null
        // javax.imageio is not on the Android compile classpath, but it exists in the JVM running the tests.
        val img = Class.forName("javax.imageio.ImageIO").getMethod("read", File::class.java).invoke(null, file)
        val cls = img.javaClass
        val w = cls.getMethod("getWidth").invoke(img) as Int
        val h = cls.getMethod("getHeight").invoke(img) as Int
        val getRgb = cls.getMethod(
            "getRGB", Int::class.java, Int::class.java, Int::class.java, Int::class.java,
            IntArray::class.java, Int::class.java, Int::class.java,
        )
        val px = getRgb.invoke(img, 0, 0, w, h, null, 0, w) as IntArray
        return PixelImage(w, h, px)
    }

    @Test
    fun hsvClassifierBasics() {
        assertEquals(BlockColor.RED, ColorClassifier.classify(0xFFC82828.toInt()))
        assertEquals(BlockColor.BLUE, ColorClassifier.classify(0xFF2541D0.toInt()))
        assertEquals(BlockColor.PINK, ColorClassifier.classify(0xFFEA58E7.toInt()))
        assertEquals(BlockColor.DARK_GREEN, ColorClassifier.classify(0xFF1A741C.toInt()))
        assertEquals(BlockColor.CYAN, ColorClassifier.classify(0xFF19E4B7.toInt()))
        assertEquals(BlockColor.YELLOW, ColorClassifier.classify(0xFFF1BB1D.toInt()))
        assertEquals(BlockColor.ORANGE, ColorClassifier.classify(0xFFFF8B2E.toInt()))
        assertEquals(BlockColor.GRAY_STONE, ColorClassifier.classify(0xFF5E7994.toInt()))
        assertEquals(BlockColor.EMPTY_BROWN, ColorClassifier.classify(0xFF7E5134.toInt()))
        assertTrue(ColorClassifier.isGrass(0xFF657335.toInt()))
    }

    @Test
    fun detectsLevel9FromReferenceScreenshot() {
        val img = loadReference()
        assumeTrue("reference screenshot not found", img != null)
        val detector = BoardDetector()

        val auto = detector.detect(img!!, GridSpec.AUTO)
        assertNotNull(auto)
        println("outer=${auto!!.boardRect} grid=${auto.gridRect} cell=${auto.cellWidth}x${auto.cellHeight} conf=${auto.confidence}")
        println(auto.boardState.toAscii())
        auto.boardState.gates.forEach { println("  $it") }
        auto.warnings.forEach { println("  warn: $it") }
        assertEquals("auto rows", 8, auto.boardState.rows)
        assertEquals("auto cols", 7, auto.boardState.cols)

        val expected = SampleLevels.level9()
        val got = auto.boardState
        // same set of (color, cells, constraint, fixed) blocks
        fun sig(b: com.farmblock.bot.solver.Block) = listOf(b.color, b.cells.toSet(), b.constraint, b.isFixed)
        assertEquals(expected.blocks.map(::sig).toSet(), got.blocks.map(::sig).toSet())
        assertEquals(expected.gates.toSet(), got.gates.toSet())
        assertTrue(got.blocks.filter { it.cells.size == 3 && it.color == BlockColor.ORANGE }.all { it.constraint == AxisConstraint.HORIZONTAL })
        assertTrue(auto.confidence > 0.5f)

        // fixed 7x8 spec gives the same result
        val fixed = detector.detect(img, GridSpec(rows = 8, cols = 7))!!
        assertEquals(got.blocks.map(::sig).toSet(), fixed.boardState.blocks.map(::sig).toSet())

        // end-to-end: detected board is solvable
        val res = PuzzleSolver().solve(got)
        assertTrue(res.message, res.solved)
        println("Detected board solved in ${res.moves.size} moves")
    }

    /**
     * Regression for the "Timeout after 20000ms" bug: a real phone screenshot of level 9 (taken with the
     * debug overlay on). The cyan `<->` arrow is tinted (S≈0.47) and was missed by the old fixed white
     * threshold, while the plain 2x2 blue block got a bogus `<->` – which made the level unsolvable, so
     * the solver searched until the timeout.
     */
    @Test
    fun detectsArrowsOnPhoneScreenshot() {
        val img = loadDoc("bug_level9_phone_overlay.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val got = BoardDetector().detect(img!!, GridSpec.AUTO)!!.boardState
        val expected = SampleLevels.level9()
        // Layout (colors, cells, stones) and gates must match exactly.
        fun shape(b: com.farmblock.bot.solver.Block) = listOf(b.color, b.cells.toSet(), b.isFixed)
        assertEquals(got.toAscii(), expected.blocks.map(::shape).toSet(), got.blocks.map(::shape).toSet())
        assertEquals(expected.gates.toSet(), got.gates.toSet())
        // Arrows: only checked on the blocks involved in the bug. In this screenshot the overlay's white
        // cell borders and labels are drawn over every block (real captures hide the overlay), which can
        // fake an arrow elsewhere, e.g. on the pink T whose centroid sits on a drawn cell border.
        fun constraintAt(r: Int, c: Int) = got.blocks.single { Cell(r, c) in it.cells }.constraint
        assertEquals("2x2 blue (6,0)", AxisConstraint.FREE, constraintAt(6, 0))
        // The arrows of the orange and cyan blocks are covered by overlay labels here; detecting them is
        // tested on the clean screenshot in separatesTouchingSameColorBlocks.
    }

    /**
     * Regression for the timeout after two steps: a dark-green block slid next to another dark-green
     * block. The seam between them is only ~20% darker than the blocks, so they were merged into one
     * S-shaped block, which made the board unsolvable.
     */
    @Test
    fun separatesTouchingSameColorBlocks() {
        val img = loadDoc("bug_level9_timeout_after_2_steps.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val got = BoardDetector().detect(img!!, GridSpec.AUTO)!!.boardState
        val level9 = SampleLevels.level9()
        val expected = level9
            .apply(com.farmblock.bot.solver.Move(8, 0, 1))
            .apply(com.farmblock.bot.solver.Move(7, 0, 2))
        assertTrue(got.toAscii(), got.sameLayoutAs(expected))
        assertEquals(expected.gates.toSet(), got.gates.toSet())
        val res = PuzzleSolver().solve(got)
        assertTrue(res.message, res.solved)
    }

    /**
     * Regression for "No gate reachable for block #2 Orange…": level 10 is 6x6 but the grid setting was
     * still 7x8 from level 9. A manual size that doesn't fit must give way to the auto-detected one.
     */
    @Test
    fun wrongManualGridFallsBackToAuto() {
        val level10 = loadDoc("bug_level10_colors.jpg")
        assumeTrue("phone screenshot not found", level10 != null)
        val auto = BoardDetector().detect(level10!!, GridSpec.AUTO)!!.boardState
        assertEquals("RROOYY\nRROOYY\nPP..gg\nPP..gg\nVVBBCC\nVVBBCC", auto.toAscii())
        assertEquals(8, auto.gates.size)
        for (spec in listOf("7x8", "6x6")) {
            assertEquals(spec, auto, BoardDetector().detect(level10, GridSpec.parse(spec))!!.boardState)
        }
        val res = PuzzleSolver().solve(auto)
        assertTrue(res.message, res.solved)

        val level9 = loadDoc("bug_level9_timeout_after_2_steps.jpg")!!
        val wrong = BoardDetector().detect(level9, GridSpec(6, 6))!!.boardState
        assertEquals(8 to 7, wrong.rows to wrong.cols)
    }

    /**
     * Regression for "No gate reachable for block #4 Purple": level 13 packs many touching blocks of the
     * same color. Perspective shifts the real boundaries up to ~0.18 cell off the uniform grid, so seams
     * were missed and the purple L, 1x1 and 1x2 became one 2x3 block.
     */
    @Test
    fun separatesAllTouchingBlocksOnLevel13() {
        val img = loadDoc("bug_level13_touching_blocks.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val got = BoardDetector().detect(img!!, GridSpec.AUTO)!!.boardState
        assertEquals("bY#VV\nbb.VV\nYY.VV\n#...#\ng..RR\ngg.RR\ngg#RR", got.toAscii())
        fun cells(vararg rc: Int) = rc.map { Cell(it / 10, it % 10) }.toSet()
        val expected = setOf(
            cells(0), cells(1), cells(10, 11), cells(20, 21),                        // blue, yellow
            cells(3, 4, 14), cells(13), cells(23, 24),                               // purple
            cells(40, 50), cells(51), cells(60, 61),                                 // green
            cells(43, 44), cells(53, 63), cells(54), cells(64),                      // red
        )
        assertEquals(expected, got.blocks.filter { !it.isFixed }.map { it.cells.toSet() }.toSet())
        assertTrue(got.blocks.all { it.constraint == AxisConstraint.FREE })
        val res = PuzzleSolver().solve(got)
        assertTrue(res.message, res.solved)
    }

    /**
     * Regression for "Block#7 EXIT RIGHT didn't move": level 14 has light AND dark blue (a dark block was
     * pushed at the light gate), arrows that are not at the block centroid, and a shadow above the bottom
     * frame that cut the frame (and its green gate) off the board.
     */
    @Test
    fun readsShadesArrowsAndBottomGateOnLevel14() {
        val img = loadDoc("bug_level14_colors_arrows.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val got = BoardDetector().detect(img!!, GridSpec.AUTO)!!.boardState
        assertEquals(
            ".bPP.R.\nbb.YYRR\n..###..\nG.###..\nGOOBYYB\nBOOGYYB\nB.###.P\n..###.P\nbbOOOGG\n.b.O.G.",
            got.toAscii(),
        )
        assertEquals(
            setOf(
                Gate(Edge.TOP, 2, 3, BlockColor.BLUE), Gate(Edge.BOTTOM, 2, 3, BlockColor.DARK_GREEN),
                Gate(Edge.LEFT, 0, 2, BlockColor.PINK), Gate(Edge.LEFT, 4, 2, BlockColor.RED),
                Gate(Edge.LEFT, 8, 2, BlockColor.ORANGE), Gate(Edge.RIGHT, 0, 2, BlockColor.YELLOW),
                Gate(Edge.RIGHT, 4, 2, BlockColor.LIGHT_BLUE), Gate(Edge.RIGHT, 8, 2, BlockColor.ORANGE),
            ),
            got.gates.toSet(),
        )
        val arrows = got.blocks.filter { it.constraint != AxisConstraint.FREE }
        assertTrue(arrows.all { it.constraint == AxisConstraint.HORIZONTAL })
        assertEquals(setOf(Cell(0, 2), Cell(1, 3), Cell(8, 2)), arrows.map { it.cells.first() }.toSet())
        val res = PuzzleSolver().solve(got)
        assertTrue(res.message, res.solved)
    }

    /** Level 15 introduces two-layer blocks: a smaller shape of another color drawn inside a block. */
    @Test
    fun readsTwoLayerBlocksOnLevel15() {
        val img = loadDoc("bug_level15_layered_blocks.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val got = BoardDetector().detect(img!!, GridSpec.AUTO)!!.boardState
        assertEquals("g..CCC\ng.YYCB\nggP..B\nC.PVYY\nC.VVVY\nBYY.gg\nBBP.Bg\nB.PBBg", got.toAscii())
        val layers = got.blocks.filter { it.inner != null }.associate { it.cells.first() to (it.color to it.inner) }
        assertEquals(
            mapOf(
                Cell(0, 0) to (BlockColor.LIGHT_GREEN to BlockColor.BLUE),
                Cell(0, 3) to (BlockColor.CYAN to BlockColor.PURPLE),
                Cell(2, 2) to (BlockColor.PINK to BlockColor.RED),
                Cell(3, 3) to (BlockColor.PURPLE to BlockColor.PINK),
                Cell(3, 4) to (BlockColor.YELLOW to BlockColor.PINK),
                Cell(5, 0) to (BlockColor.BLUE to BlockColor.PURPLE),
                Cell(5, 4) to (BlockColor.LIGHT_GREEN to BlockColor.YELLOW),
            ),
            layers,
        )
        assertEquals(13, got.blocks.size)
        val res = PuzzleSolver().solve(got)
        assertTrue(res.message, res.solved)
    }

    /**
     * Regression for "No gate reachable for block #12 Yellow": level 19 is 6x9, but the edges of its many
     * inner layers made auto-detection pick 6x10. It also has both greens and plus-shaped blocks.
     */
    @Test
    fun readsLevel19() {
        val img = loadDoc("bug_level19_layers_greens.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val got = BoardDetector().detect(img!!, GridSpec.AUTO)!!.boardState
        assertEquals(
            "..YYGG\n.G.g.G\nGGGg.G\n.GPPPR\nV.bP.R\nVbbbb.\nYggbbb\nYOOVb.\nYY.VV.",
            got.toAscii(),
        )
        assertEquals(
            mapOf(
                Cell(0, 4) to (BlockColor.DARK_GREEN to BlockColor.RED),
                Cell(1, 1) to (BlockColor.DARK_GREEN to BlockColor.ORANGE),
                Cell(3, 2) to (BlockColor.PINK to BlockColor.LIGHT_BLUE),
                Cell(4, 2) to (BlockColor.LIGHT_BLUE to BlockColor.PINK),
                Cell(5, 4) to (BlockColor.LIGHT_BLUE to BlockColor.PINK),
                Cell(6, 0) to (BlockColor.YELLOW to BlockColor.PURPLE),
                Cell(7, 3) to (BlockColor.PURPLE to BlockColor.ORANGE),
            ),
            got.blocks.filter { it.inner != null }.associate { it.cells.first() to (it.color to it.inner) },
        )
        assertEquals(13, got.blocks.size)
        val res = PuzzleSolver().solve(got)
        assertTrue(res.message, res.solved)
    }

    /**
     * Regression for "Block#12 UP 1 didn't move": the board of level 20 has a notch on the left. Its two
     * cells (grass and frame) were taken for empty floor, so the bot dragged a block into the frame.
     */
    @Test
    fun notchInTheBoardIsAWall() {
        val img = loadDoc("bug_level20_notched_board.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val got = BoardDetector().detect(img!!, GridSpec.AUTO)!!.boardState
        assertEquals("YY#GP\nYYYGP\nXYYGP\nX#..#\nb...R\nbbbbR\nbb#RR", got.toAscii())
        fun cells(vararg rc: Int) = rc.map { Cell(it / 10, it % 10) }.toSet()
        assertEquals(
            setOf(
                cells(0, 10), cells(1), cells(11, 12, 22), cells(21), // yellow
                cells(3), cells(13, 23), cells(4, 14), cells(24),     // dark green, pink
                cells(40, 50), cells(51, 52, 53), cells(60), cells(61), // light blue
                cells(44, 54), cells(63), cells(64),                  // red
            ),
            got.blocks.filter { !it.isFixed }.map { it.cells.toSet() }.toSet(),
        )
        assertEquals(
            setOf(
                Gate(Edge.TOP, 0, 1, BlockColor.DARK_GREEN), Gate(Edge.TOP, 1, 1, BlockColor.RED),
                Gate(Edge.TOP, 3, 2, BlockColor.YELLOW), Gate(Edge.RIGHT, 4, 2, BlockColor.LIGHT_BLUE),
                Gate(Edge.BOTTOM, 0, 1, BlockColor.PINK),
            ),
            got.gates.toSet(),
        )
        val solver = PuzzleSolver()
        val upper = got.blocks.single { Cell(4, 0) in it.cells }
        assertTrue(solver.legalMoves(got).none { it.blockId == upper.id && it.dr < 0 })
        val res = solver.solve(got)
        println("LEVEL20 ${res.message} ${res.moves.size} moves ${res.timeMs} ms")
        assertTrue(res.message, res.solved)
        // no other level has notches
        for (name in listOf(
            "bug_level19_layers_greens", "bug_level15_layered_blocks", "bug_level14_colors_arrows",
            "bug_level13_touching_blocks", "bug_level10_colors", "bug_level9_timeout_after_2_steps", "reference_level9",
        )) {
            val other = BoardDetector().detect(loadDoc("$name.jpg") ?: continue, GridSpec.AUTO)!!.boardState
            assertTrue(name, other.blocks.none { it.color == BlockColor.WALL })
        }
    }

    /** The fixtures are downscaled; the phone's real captures are larger. The result must not depend on it. */
    @Test
    fun detectionDoesNotDependOnResolution() {
        for (name in listOf(
            "bug_level30_big_ice_board", "bug_level27_wide_gates", "bug_level24_notch_top", "bug_level23_diamond_board", "bug_level20_notched_board", "bug_level19_layers_greens", "bug_level15_layered_blocks", "bug_level14_colors_arrows",
            "bug_level13_touching_blocks", "bug_level10_colors", "bug_level9_timeout_after_2_steps",
        )) {
            val img = loadDoc("$name.jpg") ?: continue
            val expected = BoardDetector().detect(img, GridSpec.AUTO)!!.boardState
            for (width in listOf(720, 1080, 1220, 1440)) {
                val got = BoardDetector().detect(resized(img, width), GridSpec.AUTO)!!.boardState
                assertTrue("$name @$width\n${got.toAscii()}\n${got.blocks.joinToString("\n")}", got.sameLayoutAs(expected))
                assertEquals("$name @$width", expected.gates.toSet(), got.gates.toSet())
            }
        }
    }

    /**
     * Regression for "#12 Yellow" still failing on the phone: the lowest cell of the purple gate on level 19
     * was barely recognized, so tiny differences to the fixture lost it. Gates must survive a board
     * rectangle that is a few pixels off and a slightly darker or brighter screen.
     */
    @Test
    fun gatesSurviveSmallBoardRectErrors() {
        for (name in listOf(
            "bug_level30_big_ice_board", "bug_level27_wide_gates", "bug_level24_notch_top", "bug_level23_diamond_board", "bug_level20_notched_board", "bug_level19_layers_greens", "bug_level15_layered_blocks", "bug_level14_colors_arrows",
            "bug_level13_touching_blocks", "bug_level10_colors", "bug_level9_timeout_after_2_steps",
        )) {
            val img = loadDoc("$name.jpg") ?: continue
            val d = BoardDetector().detect(img, GridSpec.AUTO)!!
            val st = d.boardState
            for (left in listOf(-5, 0, 5)) for (right in listOf(-5, 0, 5)) {
                val outer = d.boardRect.copy(left = d.boardRect.left + left, right = d.boardRect.right + right)
                val got = BoardDetector().analyzeGrid(img, outer, d.gridRect, st.rows, st.cols).boardState
                assertEquals("$name $left $right", st.gates.toSet(), got.gates.toSet())
            }
            for (gain in listOf(0.93f, 1.07f)) {
                val shaded = PixelImage(img.width, img.height, IntArray(img.pixels.size) { i ->
                    val p = img.pixels[i]
                    var out = 0xFF
                    for (shift in intArrayOf(16, 8, 0)) {
                        out = (out shl 8) or (((p shr shift) and 0xFF) * gain).toInt().coerceAtMost(255)
                    }
                    out
                })
                val got = BoardDetector().analyzeGrid(shaded, d.boardRect, d.gridRect, st.rows, st.cols).boardState
                assertEquals("$name gain $gain", st.gates.toSet(), got.gates.toSet())
            }
        }
    }

    /** Bilinear resize. */
    private fun resized(img: PixelImage, width: Int): PixelImage {
        val k = img.width.toFloat() / width
        val height = (img.height / k).toInt()
        return PixelImage(width, height, IntArray(width * height) { i ->
            val x = ((i % width + 0.5f) * k - 0.5f).coerceAtLeast(0f)
            val y = ((i / width + 0.5f) * k - 0.5f).coerceAtLeast(0f)
            val fx = x - x.toInt()
            val fy = y - y.toInt()
            var out = 0xFF
            for (shift in intArrayOf(16, 8, 0)) {
                fun ch(dx: Int, dy: Int) = (img.get(x.toInt() + dx, y.toInt() + dy) shr shift) and 0xFF
                val top = ch(0, 0) * (1 - fx) + ch(1, 0) * fx
                val bottom = ch(0, 1) * (1 - fx) + ch(1, 1) * fx
                out = (out shl 8) or (top * (1 - fy) + bottom * fy + 0.5f).toInt()
            }
            out
        })
    }

    @Test
    fun levelsWithoutLayersHaveNone() {
        for (name in listOf(
            "bug_level14_colors_arrows", "bug_level13_touching_blocks", "bug_level10_colors",
            "bug_level9_timeout_after_2_steps", "reference_level9",
        )) {
            val img = loadDoc("$name.jpg") ?: continue
            val got = BoardDetector().detect(img, GridSpec.AUTO)!!.boardState
            assertTrue(name, got.blocks.none { it.inner != null })
        }
    }

    /** Auto grid size must survive a nearly empty board (Step/Auto pressed late in a level). */
    @Test
    fun autoGridWorksWithOneBlockLeft() {
        val img = loadDoc("bug_level10_colors.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val d = BoardDetector().detect(img!!, GridSpec.AUTO)!!
        val px = img.pixels.copyOf()
        val w = (2 * d.cellWidth).toInt()
        val h = (2 * d.cellHeight).toInt()
        val x0 = d.gridRect.left.toInt()
        val y0 = d.gridRect.top.toInt()
        // copy the empty 2x2 floor in the middle (without the edges of its neighbors) over every other
        // block except the red one
        for (br in 0..2) for (bc in 0..2) if ((br to bc) != (0 to 0) && (br to bc) != (1 to 1)) {
            for (y in 0 until h) for (x in 0 until w) {
                px[(y0 + br * h + y) * img.width + x0 + bc * w + x] =
                    img.get(x0 + w + x.coerceIn(8, w - 9), y0 + h + y.coerceIn(12, h - 13))
            }
        }
        val got = BoardDetector().detect(PixelImage(img.width, img.height, px), GridSpec.AUTO)!!.boardState
        assertEquals("RR....\nRR....\n......\n......\n......\n......", got.toAscii())
    }

    /** Level 23: diamond-shaped board, two of its four gates sit on inner edges. */
    @Test
    fun diamondBoardWithGatesOnInnerEdges() {
        val img = loadDoc("bug_level23_diamond_board.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val d = BoardDetector().detect(img!!, GridSpec.AUTO)!!
        val got = d.boardState
        assertEquals("XX.OXX\nXRROOX\n.RROYY\nX...YX\nXBBOOX\n..RY..\nXRRYYX\nXXR.XX", got.toAscii())
        assertEquals(7, got.blocks.count { !it.isFixed })
        assertEquals(
            setOf(
                Gate(Edge.TOP, 2, 2, BlockColor.RED), Gate(Edge.BOTTOM, 2, 2, BlockColor.ORANGE),
                Gate(Edge.LEFT, 3, 2, BlockColor.YELLOW, line = 1), Gate(Edge.RIGHT, 3, 2, BlockColor.BLUE, line = 4),
            ),
            got.gates.toSet(),
        )
        val result = PuzzleSolver().solve(got)
        assertTrue(result.message, result.solved)
        println("level 23: ${result.moves.size} moves, ${result.statesExplored} states, ${result.timeMs}ms ${result.message}")
        // the exit drag must end just outside the inner gate, not at the far side of the screen
        val blue = got.blocks.first { it.color == BlockColor.BLUE }.translated(0, 2)
        assertEquals(d.toScreen(4.5, 5.5).first, d.exitPoint(blue, Edge.RIGHT, 0.5f).first, 1f)
    }

    /**
     * Regression for "Block#6 DOWN 1 didn't move": the pale patch on one arm of the right red L made its other
     * arm look like a seam, so the L was read as two blocks.
     */
    @Test
    fun palePatchIsNotASeam() {
        val img = loadDoc("bug_level24_notch_top.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val got = BoardDetector().detect(img!!, GridSpec.AUTO)!!.boardState
        assertEquals("BBXXX.G\nB..#VV.\nRRCOV..\nRVCGCRR\n.V.GC.R\nOVggCOO\nBB.g.OO", got.toAscii())
        val red = got.blocks.filter { it.color == BlockColor.RED }.map { it.cells.toSet() }.toSet()
        assertEquals(setOf(setOf(Cell(2, 0), Cell(2, 1), Cell(3, 0)), setOf(Cell(3, 5), Cell(3, 6), Cell(4, 6))), red)
        assertEquals("touching orange blocks stay apart", 4, got.blocks.count { it.color == BlockColor.ORANGE })
        assertEquals(15, got.blocks.count { !it.isFixed })
        val res = PuzzleSolver().solve(got)
        println("LEVEL24 ${res.message} ${res.moves.size} moves ${res.timeMs} ms")
        assertTrue(res.message, res.solved)
    }

    /**
     * Level 25: frozen blocks. The only screenshot was taken behind a dark popup; the picture was brightened
     * again and the parts under the popup were painted in, so only the ice, frame and visible blocks are real.
     */
    @Test
    fun frozenBlocksAreDetected() {
        val img = loadDoc("level25_ice_restored.jpg")
        assumeTrue("screenshot not found", img != null)
        for (width in listOf(img!!.width, 720, 1080, 1440)) {
            val screen = if (width == img.width) img else resized(img, width)
            val d = BoardDetector().detect(screen, GridSpec.AUTO)!!
            val got = d.boardState
            assertEquals("@$width", "II.gg\n....g\n.....\n..O..\nV.O..\nVV.II", got.toAscii())
            assertTrue(got.hasIce && got.blocks.filter { it.color == BlockColor.ICE }.all { it.isFixed })
            assertEquals(
                setOf(
                    Gate(Edge.TOP, 0, 2, BlockColor.BLUE), Gate(Edge.TOP, 2, 1, BlockColor.ORANGE), Gate(Edge.TOP, 3, 2, BlockColor.PURPLE),
                    Gate(Edge.BOTTOM, 0, 2, BlockColor.LIGHT_GREEN), Gate(Edge.BOTTOM, 2, 1, BlockColor.ORANGE), Gate(Edge.BOTTOM, 3, 2, BlockColor.YELLOW),
                ),
                got.gates.toSet(),
            )
            val res = PuzzleSolver().solve(got)
            assertTrue(res.message, res.solved)
            assertEquals("all visible blocks leave", 3, res.moves.count { it.isExit })
        }
    }

    /** Level 30: 12 rows were counted as 11, because lines in the middle are 0.27 cell off an even grid. */
    @Test
    fun largestBoardIsReadWithAnyGridSetting() {
        val img = loadDoc("bug_level30_big_ice_board.jpg")
        assumeTrue("phone screenshot not found", img != null)
        for (spec in listOf("Auto", "6x6", "5x5", "7x7", "8x8", "7x8")) {
            val got = BoardDetector().detect(img!!, GridSpec.parse(spec))!!.boardState
            assertEquals(
                spec, "YRRbbVVG\nY.####.G\nYY#II#GG\n..#II#..\nB.#I.#.P\nBIIICC.P\nB.OOIIIP\n..#.I#..\nOO#BY#GG\n.O#BY#GG\nb.####PP\nbbggRR.P",
                got.toAscii(),
            )
            assertEquals(17, got.blocks.count { !it.isFixed })
            assertEquals(
                setOf(
                    Gate(Edge.TOP, 0, 2, BlockColor.YELLOW), Gate(Edge.TOP, 6, 2, BlockColor.DARK_GREEN),
                    Gate(Edge.BOTTOM, 0, 2, BlockColor.RED), Gate(Edge.BOTTOM, 6, 2, BlockColor.LIGHT_GREEN),
                    Gate(Edge.LEFT, 1, 3, BlockColor.ORANGE), Gate(Edge.LEFT, 5, 2, BlockColor.LIGHT_BLUE), Gate(Edge.LEFT, 8, 3, BlockColor.BLUE),
                    Gate(Edge.RIGHT, 1, 3, BlockColor.PINK), Gate(Edge.RIGHT, 5, 2, BlockColor.PURPLE), Gate(Edge.RIGHT, 8, 3, BlockColor.CYAN),
                ),
                got.gates.toSet(),
            )
        }
    }

    /** Drags are only as good as this: block edges measured by hand in the level 27 screenshot. */
    @Test
    fun toScreenFollowsThePerspective() {
        val img = loadDoc("bug_level27_wide_gates.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val d = BoardDetector().detect(img!!, GridSpec.AUTO)!!
        assertEquals("YYRgPgg\nYYRgPgg\n..ggg..\nXC.g.YX\nX.RPY.X\nX.RPY.X\n.P.b.R.\nYYbbbCC\nYY...CC", d.boardState.toAscii())
        for ((r, y) in listOf(2 to 727, 3 to 824, 4 to 925, 6 to 1132, 7 to 1239, 8 to 1346, 9 to 1455)) {
            assertEquals("row $r", y.toFloat(), d.toScreen(r.toDouble(), 3.5).second, 6f)
        }
        for ((c, x) in listOf(0 to 97, 2 to 298, 3 to 399, 4 to 500, 5 to 601, 7 to 802)) assertEquals("top, column $c", x.toFloat(), d.toScreen(1.0, c.toDouble()).first, 6f)
        for ((c, x) in listOf(0 to 74, 2 to 289, 5 to 610, 7 to 826)) assertEquals("bottom, column $c", x.toFloat(), d.toScreen(7.6, c.toDouble()).first, 6f)
    }

    /** Boards without movable blocks are real, too: the level is done, or only ice is left to break. */
    @Test
    fun emptyBoardIsStillABoard() {
        val img = loadDoc("bug_level10_colors.jpg")
        assumeTrue("phone screenshot not found", img != null)
        val d = BoardDetector().detect(img!!, GridSpec.AUTO)!!
        val empty = Screens.render(img, d, d.boardState.copy(blocks = emptyList()))
        assertTrue(BoardDetector().detectExact(empty, 6, 6)!!.boardState.isSolved)
    }

    /** The "time up" popup was read as a board of light blue, orange, … blocks. */
    @Test
    fun popupIsNotABoard() {
        val img = loadDoc("popup_time_up.jpg")
        assumeTrue("phone screenshot not found", img != null)
        assertEquals(null, BoardDetector().detect(img!!, GridSpec.AUTO))
        assertEquals(null, BoardDetector().detectExact(img, 9, 7))
    }

    @Test
    fun gateParsingOfGridSpec() {
        assertEquals(GridSpec(6, 6), GridSpec.parse("6x6"))
        assertEquals(GridSpec(rows = 8, cols = 7), GridSpec.parse("7x8"))
        assertTrue(GridSpec.parse("Auto").isAuto)
        assertEquals(Gate(Edge.TOP, 2, 3, BlockColor.RED).covers(4), true)
    }
}
