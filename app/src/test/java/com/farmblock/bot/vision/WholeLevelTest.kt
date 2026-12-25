package com.farmblock.bot.vision

import com.farmblock.bot.solver.PuzzleSolver
import org.junit.Assert.assertTrue
import org.junit.Test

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

    @Test fun level27() = play("bug_level27_wide_gates")

    private fun play(name: String) {
        val img = Screens.loadDoc("$name.jpg") ?: return
        val detector = BoardDetector()
        val start = detector.detect(img)!!
        val moves = PuzzleSolver(improveMs = 300).solve(start.boardState).moves
        assertTrue(name, moves.isNotEmpty())
        var state = start.boardState
        moves.forEachIndexed { k, move ->
            state = state.apply(move)
            val screen = Screens.render(img, start, state)
            val got = detector.follow(screen, start).boardState
            assertTrue("$name: no ice in this level", !got.hasIce)
            assertTrue("$name after ${k + 1} $move, expected\n${state.toAscii()}\ngot\n${got.toAscii()}", got.sameCellColorsAs(state))
            if (k % 10 == 0) {
                val full = detector.detectExact(screen, state.rows, state.cols)!!.boardState
                assertTrue("$name full detection after ${k + 1}\n${full.toAscii()}", full.sameCellColorsAs(state))
            }
        }
    }
}
