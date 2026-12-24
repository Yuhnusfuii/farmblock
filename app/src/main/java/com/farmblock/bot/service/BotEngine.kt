package com.farmblock.bot.service

import android.graphics.Bitmap
import android.util.Log
import com.farmblock.bot.BotSettings
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Move
import com.farmblock.bot.solver.PuzzleSolver
import com.farmblock.bot.vision.BoardDetector
import com.farmblock.bot.vision.DetectedBoard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * capture → detect → solve → execute pipeline shared by the floating controls.
 * All methods are suspend functions; cancel the calling coroutine to stop the bot.
 */
class BotEngine(
    private val settings: BotSettings,
    private val ui: Ui,
) {
    interface Ui {
        fun status(text: String)
        fun board(detected: DetectedBoard?, state: BoardState?, next: Move?)

        /** Hide overlays so they don't appear in the screenshot. */
        suspend fun beforeCapture()
        suspend fun afterCapture()
    }

    class Plan(val detected: DetectedBoard, val result: PuzzleSolver.Result)

    private val detector = BoardDetector()
    private val solver = PuzzleSolver()

    private fun service(): BotAccessibilityService =
        BotAccessibilityService.instance ?: throw IllegalStateException("Accessibility service is not enabled")

    /** Captures the screen, detects the board and solves it. */
    suspend fun analyze(): Plan? {
        val svc = service()
        ui.status("📸 Capturing…")
        ui.beforeCapture()
        val bmp: Bitmap? = try { svc.capture() } finally { ui.afterCapture() }
        if (bmp == null) { ui.status("❌ Screenshot failed"); return null }

        ui.status("🔍 Detecting board…")
        val detected = withContext(Dispatchers.Default) { detector.detect(bmp, settings.gridSpec) }
        bmp.recycle()
        if (detected == null) {
            ui.status("❌ Board not found"); ui.board(null, null, null); return null
        }
        val st = detected.boardState
        ui.board(detected, st, null)
        if (st.isSolved) { ui.status("✅ Board is empty"); return Plan(detected, PuzzleSolver.Result(true, emptyList(), 0, 0, "Empty")) }

        ui.status("🧠 Solving ${st.cols}x${st.rows}, ${st.blocks.count { !it.isFixed }} blocks…")
        val res = withContext(Dispatchers.Default) { solver.solve(st) }
        Log.i(TAG, "solve: ${res.message} moves=${res.moves.size} states=${res.statesExplored} ${res.timeMs}ms")
        if (!res.solved) {
            ui.status("❌ ${res.message} (conf ${"%.0f".format(detected.confidence * 100)}%)")
            return Plan(detected, res)
        }
        ui.board(detected, st, res.moves.firstOrNull())
        ui.status("✅ ${res.moves.size} moves (${res.timeMs} ms)")
        return Plan(detected, res)
    }

    /** Executes a single move on the screen. Returns the board after the move. */
    suspend fun execute(detected: DetectedBoard, state: BoardState, move: Move): BoardState {
        val block = state.block(move.blockId) ?: return state
        val (sx, sy) = detected.grabPoint(block)
        val (ex, ey) = if (move.exitEdge != null) detected.exitPoint(block, move.exitEdge)
        else sx + move.dc * detected.cellWidth to sy + move.dr * detected.cellHeight
        val ok = service().drag(sx, sy, ex, ey, settings.dragDurationMs)
        if (!ok) Log.w(TAG, "gesture cancelled for $move")
        return state.apply(move)
    }

    /** Step: capture → detect → solve → execute only the next move. */
    suspend fun step() {
        val plan = analyze() ?: return
        val move = plan.result.moves.firstOrNull() ?: return
        ui.status("▶ $move")
        val after = execute(plan.detected, plan.detected.boardState, move)
        ui.board(plan.detected, after, null)
        ui.status("✔ $move  (${plan.result.moves.size - 1} left)")
    }

    /** Auto: runs the whole plan, then re-captures to verify; re-plans up to [maxRounds] times. */
    suspend fun autoSolve(maxRounds: Int = 3) {
        repeat(maxRounds) { round ->
            val plan = analyze()
            if (plan == null) {
                // After a full round the board usually disappears behind the "level complete" screen.
                if (round > 0) ui.status("🎉 Level complete?")
                return
            }
            if (!plan.result.solved) return
            val moves = plan.result.moves
            if (moves.isEmpty()) { ui.status("🎉 Done"); return }
            var state = plan.detected.boardState
            for ((i, move) in moves.withIndex()) {
                coroutineContext.ensureActive()
                ui.board(plan.detected, state, move)
                ui.status("▶ ${i + 1}/${moves.size}: $move")
                state = execute(plan.detected, state, move)
                // exits trigger a longer animation in the game
                delay(settings.stepDelayMs + if (move.isExit) EXIT_EXTRA_DELAY_MS else 0)
            }
            ui.board(plan.detected, state, null)
            ui.status("🔁 Verifying (round ${round + 1})…")
            delay(VERIFY_DELAY_MS)
        }
        ui.status("⚠ Stopped after $maxRounds rounds")
    }

    companion object {
        private const val TAG = "FarmBlockBot"
        private const val EXIT_EXTRA_DELAY_MS = 250L
        private const val VERIFY_DELAY_MS = 800L
    }
}
