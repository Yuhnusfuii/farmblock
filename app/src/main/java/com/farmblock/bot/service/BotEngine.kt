package com.farmblock.bot.service

import android.graphics.Bitmap
import android.util.Log
import com.farmblock.bot.BotSettings
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Move
import com.farmblock.bot.solver.PuzzleSolver
import com.farmblock.bot.vision.BoardDetector
import com.farmblock.bot.vision.DetectedBoard
import com.farmblock.bot.vision.PixelImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * capture → detect → solve → execute → verify pipeline shared by the floating controls.
 *
 * Execution is closed-loop: after every drag the screen is re-captured and compared with the
 * expected board. A move only counts once the board is seen to have changed accordingly; a drag
 * that didn't register is retried with a slower gesture, and any unexpected board triggers a re-plan.
 *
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

        /** Make overlays non-touchable / hidden so they can't intercept or block the injected drag. */
        suspend fun beforeGesture() = Unit
        suspend fun afterGesture() = Unit
    }

    class Plan(val detected: DetectedBoard, val result: PuzzleSolver.Result)

    /** Result of a screen scan. */
    private sealed interface Scan {
        data object NoScreenshot : Scan
        data object NoBoard : Scan
        class Found(val detected: DetectedBoard) : Scan
    }

    /** Outcome of executing one move and checking the screen afterwards. */
    private sealed interface MoveResult {
        /** The board now matches `state.apply(move)`. */
        data object Matched : MoveResult

        /** The board did not change at all – the drag didn't register (even after retries). */
        data object Unchanged : MoveResult

        /** The board could not be detected any more (level-complete screen, popup, …). */
        data object Lost : MoveResult

        /** The board changed, but not as planned (partial slide, misdetection, …). */
        class Changed(val detected: DetectedBoard) : MoveResult
    }

    private val detector = BoardDetector()
    private val solver = PuzzleSolver()

    /**
     * Rest of the current solution and the board it starts from, so pressing Step again continues the
     * plan instead of solving from scratch. Only used when the captured screen shows exactly that board.
     */
    private class Remaining(val state: BoardState, val moves: List<Move>)

    private var remaining: Remaining? = null

    private fun service(): BotAccessibilityService =
        BotAccessibilityService.instance ?: throw IllegalStateException("Accessibility service is not enabled")

    /**
     * Captures the screen (with overlays hidden) and runs the detector. With [playing] set, the grid size
     * of that board is used: the size can't change mid-level, and auto-detection has less to go on once
     * most blocks are gone.
     */
    private suspend fun scan(playing: BoardState? = null): Scan {
        val svc = service()
        ui.beforeCapture()
        val captured: Bitmap? = try { svc.capture() } finally { ui.afterCapture() }
        val bmp = captured ?: return Scan.NoScreenshot
        val detected = try {
            withContext(Dispatchers.Default) {
                val img = PixelImage.fromBitmap(bmp)
                val next = remaining?.state
                when {
                    playing != null -> detector.detectExact(img, playing.rows, playing.cols)
                    else -> next?.let { detector.detectExact(img, it.rows, it.cols) }
                        ?.takeIf { it.boardState.sameCellColorsAs(next) }
                        ?: detector.detect(img, settings.gridSpec)
                }
            }
        } finally {
            bmp.recycle()
        }
        return if (detected == null) Scan.NoBoard else Scan.Found(detected)
    }

    /** Captures the screen, detects the board and solves it. */
    suspend fun analyze(): Plan? {
        ui.status("📸 Capturing…")
        return when (val s = scan()) {
            Scan.NoScreenshot -> { ui.status("❌ Screenshot failed"); null }
            Scan.NoBoard -> { ui.status("❌ Board not found"); ui.board(null, null, null); null }
            is Scan.Found -> solve(s.detected)
        }
    }

    /** Solves the board in [detected], updating the UI. */
    private suspend fun solve(detected: DetectedBoard): Plan {
        val known = remaining?.takeIf {
            it.moves.isNotEmpty() && it.state.sameCellColorsAs(detected.boardState) &&
                it.state.gates.toSet() == detected.boardState.gates.toSet()
        }
        if (known != null) {
            // keep the known blocks: their ids match the planned moves
            val current = detected.copy(boardState = known.state)
            ui.board(current, known.state, known.moves.first())
            ui.status("✅ ${known.moves.size} moves left")
            return Plan(current, PuzzleSolver.Result(true, known.moves, 0, 0, "Continuing plan"))
        }
        remaining = null

        val st = detected.boardState
        ui.board(detected, st, null)
        if (st.isSolved) {
            ui.status("✅ Board is empty")
            return Plan(detected, PuzzleSolver.Result(true, emptyList(), 0, 0, "Empty"))
        }

        ui.status("🧠 Solving ${st.cols}x${st.rows}, ${st.blocks.count { !it.isFixed }} blocks…")
        val job = coroutineContext.job
        // shouldStop lets the Stop button abort a long search instead of waiting for the timeout
        val res = withContext(Dispatchers.Default) { solver.solve(st) { !job.isActive } }
        Log.i(TAG, "solve: ${res.message} moves=${res.moves.size} states=${res.statesExplored} ${res.timeMs}ms")
        if (!res.solved) {
            detected.warnings.forEach { Log.w(TAG, "detector: $it") }
            Log.w(TAG, "unsolved board:\n${st.toAscii()}\n${st.blocks.joinToString("\n")}")
            ui.status("❌ ${res.message} (conf ${"%.0f".format(detected.confidence * 100)}%)")
            return Plan(detected, res)
        }
        remaining = Remaining(st, res.moves)
        ui.board(detected, st, res.moves.firstOrNull())
        ui.status("✅ ${res.moves.size} moves (${res.timeMs} ms)")
        return Plan(detected, res)
    }

    /**
     * Performs the drag for a single move on the screen (no verification).
     * Returns false if the gesture was rejected or cancelled by the system.
     */
    suspend fun execute(
        detected: DetectedBoard,
        state: BoardState,
        move: Move,
        durationMs: Long = settings.dragDurationMs,
    ): Boolean {
        val block = state.block(move.blockId) ?: return false
        val (sx, sy) = detected.grabPoint(block)
        val (ex, ey) = if (move.exitEdge != null) detected.exitPoint(block, move.exitEdge)
        else sx + move.dc * detected.cellWidth to sy + move.dr * detected.cellHeight
        ui.beforeGesture()
        val ok = try {
            service().drag(sx, sy, ex, ey, durationMs)
        } finally {
            ui.afterGesture()
        }
        if (!ok) Log.w(TAG, "gesture cancelled for $move")
        return ok
    }

    /**
     * Executes [move] and verifies it on screen. If the board didn't change, the move is retried
     * up to [retries] times with progressively slower drags.
     */
    private suspend fun performVerified(
        detected: DetectedBoard,
        state: BoardState,
        move: Move,
        progress: String,
        retries: Int,
    ): MoveResult {
        val expected = state.apply(move)
        for (attempt in 0..retries) {
            coroutineContext.ensureActive()
            val factor = RETRY_FACTORS[attempt.coerceAtMost(RETRY_FACTORS.lastIndex)]
            if (attempt == 0) ui.status("▶ $progress: $move")
            else ui.status("⚠ Retry $attempt/$retries: $move (drag didn't register)…")
            execute(detected, state, move, (settings.dragDurationMs * factor).toLong())
            // exits trigger a longer animation in the game
            delay(settings.stepDelayMs + if (move.isExit) EXIT_EXTRA_DELAY_MS else 0)

            val result = verify(state, expected)
            if (result != MoveResult.Unchanged) return result
            Log.w(TAG, "board unchanged after $move (attempt ${attempt + 1})")
        }
        return MoveResult.Unchanged
    }

    /**
     * Re-captures the screen and classifies it against the board [before] the move and the
     * [expected] board after it. Ambiguous results (mid-animation frame, transient popup) are
     * re-checked once after a short settle delay before being reported.
     */
    private suspend fun verify(before: BoardState, expected: BoardState): MoveResult {
        repeat(VERIFY_ATTEMPTS) { attempt ->
            val now = (scan(playing = expected) as? Scan.Found)?.detected
            when {
                now != null && now.boardState.sameCellColorsAs(expected) -> return MoveResult.Matched
                now != null && now.boardState.sameCellColorsAs(before) -> return MoveResult.Unchanged
                attempt < VERIFY_ATTEMPTS - 1 -> delay(SETTLE_DELAY_MS)
                now == null -> return MoveResult.Lost
                else -> return MoveResult.Changed(now)
            }
        }
        return MoveResult.Lost // unreachable
    }

    /** Step: capture → detect → solve → execute and verify only the next move. */
    suspend fun step() {
        val plan = analyze() ?: return
        if (!plan.result.solved) return
        val moves = plan.result.moves
        val move = moves.firstOrNull() ?: return
        val state = plan.detected.boardState
        val expected = state.apply(move)
        when (val r = performVerified(plan.detected, state, move, "Step", retries = STEP_RETRIES)) {
            MoveResult.Matched -> {
                remaining = Remaining(expected, moves.drop(1))
                ui.board(plan.detected, expected, moves.getOrNull(1))
                ui.status(if (expected.isSolved) "🎉 Done" else "✔ $move  (${moves.size - 1} left)")
            }
            MoveResult.Unchanged -> {
                remaining = null // the plan may rest on a misdetected block: detect and solve afresh
                ui.board(plan.detected, state, move)
                ui.status("⚠ Block didn't move — try increasing Drag Duration")
            }
            MoveResult.Lost ->
                ui.status(if (expected.isSolved) "🎉 Level complete?" else "⚠ Board not visible after move")
            is MoveResult.Changed -> {
                ui.board(r.detected, r.detected.boardState, null)
                ui.status(
                    if (r.detected.boardState.isSolved) "🎉 Done"
                    else "⚠ Board changed unexpectedly — press Step to re-plan"
                )
            }
        }
    }

    /**
     * Auto: executes the plan move by move, verifying each one on screen. The move counter only
     * advances when the board is seen to match the expected result; unexpected boards are re-solved
     * (up to [maxReplans] times) and drags that never register stop the bot with an explanation.
     */
    suspend fun autoSolve(maxReplans: Int = 5) {
        var plan = analyze() ?: return
        if (!plan.result.solved) return
        var detected = plan.detected
        var state = detected.boardState
        var moves = plan.result.moves
        var idx = 0
        var done = 0
        var replans = 0

        while (true) {
            coroutineContext.ensureActive()
            if (state.isSolved) { ui.board(detected, state, null); ui.status("🎉 Done ($done moves)"); return }
            if (idx >= moves.size) {
                // Plan exhausted but the board isn't empty – shouldn't happen; re-plan from the screen.
                if (++replans > maxReplans) { ui.status("⚠ Stopped after $maxReplans re-plans"); return }
                plan = analyze() ?: return
                if (!plan.result.solved) return
                detected = plan.detected; state = detected.boardState; moves = plan.result.moves; idx = 0
                continue
            }

            val move = moves[idx]
            ui.board(detected, state, move)
            val progress = "${done + 1} (${idx + 1}/${moves.size})"
            when (val r = performVerified(detected, state, move, progress, retries = AUTO_RETRIES)) {
                MoveResult.Matched -> {
                    state = state.apply(move)
                    idx++; done++
                    remaining = Remaining(state, moves.drop(idx))
                }
                MoveResult.Unchanged -> {
                    remaining = null
                    ui.board(detected, state, move)
                    ui.status("❌ $move didn't move after ${AUTO_RETRIES + 1} tries — đọc nhầm khối hoặc kéo quá nhanh / misread block or drag too fast")
                    return
                }
                MoveResult.Lost -> {
                    val expected = state.apply(move)
                    ui.board(detected, expected, null)
                    ui.status(if (expected.isSolved) "🎉 Level complete (${done + 1} moves)" else "⚠ Board not visible — stopped")
                    return
                }
                is MoveResult.Changed -> {
                    done++ // the board did change, so something was moved
                    val now = r.detected
                    if (now.boardState.isSolved) { ui.board(now, now.boardState, null); ui.status("🎉 Done ($done moves)"); return }
                    // A stripped outer layer is progress even if the inner block ended up somewhere else
                    val layerStripped = now.boardState.blocks.count { it.inner != null } < state.blocks.count { it.inner != null }
                    if (!layerStripped && ++replans > maxReplans) { ui.status("⚠ Stopped after $maxReplans re-plans"); return }
                    Log.i(TAG, "unexpected board after $move, re-planning:\n${now.boardState.toAscii()}")
                    ui.status("🔁 Board differs from plan — re-solving…")
                    plan = solve(now)
                    if (!plan.result.solved) return
                    detected = now; state = now.boardState; moves = plan.result.moves; idx = 0
                }
            }
        }
    }

    companion object {
        private const val TAG = "FarmBlockBot"
        private const val EXIT_EXTRA_DELAY_MS = 250L
        private const val SETTLE_DELAY_MS = 600L
        private const val VERIFY_ATTEMPTS = 2
        private const val AUTO_RETRIES = 2
        private const val STEP_RETRIES = 1

        /** Drag-duration multipliers for the first attempt and each retry. */
        private val RETRY_FACTORS = floatArrayOf(1.0f, 1.4f, 1.7f)
    }
}
