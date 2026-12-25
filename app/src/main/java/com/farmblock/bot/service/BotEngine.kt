package com.farmblock.bot.service

import android.util.Log
import com.farmblock.bot.solver.BlockColor
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.Move
import com.farmblock.bot.solver.Plans
import com.farmblock.bot.solver.PuzzleSolver
import com.farmblock.bot.vision.BoardDetector
import com.farmblock.bot.vision.BoardRect
import com.farmblock.bot.vision.DetectedBoard
import com.farmblock.bot.vision.GridSpec
import com.farmblock.bot.vision.PixelImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * capture → detect → solve → execute → verify pipeline shared by the floating controls.
 *
 * Execution is closed-loop: after every drag the screen is re-captured and compared with the
 * expected board. A move only counts once the board is seen to have changed accordingly; a drag
 * that didn't register is retried with a slower gesture. After an unexpected result the plan is picked up
 * again ([Plans.resume]); only if that fails the board is solved afresh.
 *
 * All methods are suspend functions; cancel the calling coroutine to stop the bot.
 */
class BotEngine(
    private val settings: Tuning,
    private val ui: Ui,
    /** The phone, or null while the accessibility service is off. */
    private val device: () -> Device?,
) {
    /** User settings the engine needs. */
    interface Tuning {
        val gridSpec: GridSpec
        val dragDurationMs: Long
        val stepDelayMs: Long
    }

    /** Eyes, hands and clock; an interface so that whole levels can be played in unit tests. */
    interface Device {
        suspend fun screenshot(): PixelImage?
        suspend fun drag(points: List<Pair<Float, Float>>, durationMs: Long): Boolean
        fun now(): Long
        suspend fun pause(ms: Long)
    }

    interface Ui {
        fun status(text: String)
        fun board(detected: DetectedBoard?, state: BoardState?, next: Move?)

        /** Hide overlays so they don't appear in the screenshot, or at least not in [area] if given. */
        suspend fun beforeCapture(area: BoardRect? = null)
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
    private val solver = PuzzleSolver(fewestDrags = true, improveMs = 3_000)

    /** For re-planning in the middle of a level: the clock is running, so a good enough plan soon is better. */
    private val quickSolver = PuzzleSolver(fewestDrags = true, improveMs = 1_000)

    /** Drags around a corner that went wrong in a row; after [MAX_CORNER_FAILURES] every move gets its own drag. */
    private var cornerFailures = 0

    /**
     * Rest of the current solution and the board it starts from, so pressing Step again continues the
     * plan instead of solving from scratch. Only used when the captured screen shows exactly that board.
     */
    private class Remaining(val state: BoardState, val moves: List<Move>)

    private var remaining: Remaining? = null

    private fun service(): Device =
        device() ?: throw IllegalStateException("Accessibility service is not enabled")

    /**
     * Captures the screen (with overlays hidden) and runs the detector. With [playing] set, the grid size
     * of that board is used: the size can't change mid-level, and auto-detection has less to go on once
     * most blocks are gone. With [quick] only its cells are read again (see [BoardDetector.follow]).
     */
    private suspend fun scan(playing: DetectedBoard? = null, quick: Boolean = false): Scan {
        val svc = service()
        ui.beforeCapture(playing?.boardRect.takeIf { quick })
        val captured = try { svc.screenshot() } finally { ui.afterCapture() }
        val img = captured ?: return Scan.NoScreenshot
        val detected = withContext(Dispatchers.Default) {
            val next = remaining?.state
            when {
                playing != null && quick -> detector.follow(img, playing)
                playing != null -> detector.detectExact(img, playing.boardState.rows, playing.boardState.cols)
                else -> next?.let { detector.detectExact(img, it.rows, it.cols) }
                    ?.takeIf { it.boardState.sameCellColorsAs(next) }
                    ?: detector.detect(img, settings.gridSpec)
            }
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
    private suspend fun solve(detected: DetectedBoard, solver: PuzzleSolver = this.solver): Plan {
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
     * Performs the drag for [moves] of one block on the screen (no verification): one straight stroke per move,
     * all in one gesture. Returns false if the gesture was rejected or cancelled by the system.
     */
    suspend fun execute(
        detected: DetectedBoard,
        state: BoardState,
        moves: List<Move>,
        durationMs: Long = settings.dragDurationMs,
    ): Boolean {
        val block = state.block(moves.first().blockId) ?: return false
        val points = detected.dragPath(block, moves)
        ui.beforeGesture()
        val ok = try {
            service().drag(points, durationMs)
        } finally {
            ui.afterGesture()
        }
        if (!ok) Log.w(TAG, "gesture cancelled for $moves")
        return ok
    }

    /**
     * Executes [moves] (of one block, see [execute]) and verifies the result on screen. If the board didn't
     * change, the drag is retried up to [retries] times, slower each time.
     */
    private suspend fun performVerified(
        detected: DetectedBoard,
        state: BoardState,
        moves: List<Move>,
        progress: String,
        retries: Int,
    ): MoveResult {
        val expected = moves.fold(state) { b, m -> b.apply(m) }
        val label = moves.joinToString(" → ")
        for (attempt in 0..retries) {
            coroutineContext.ensureActive()
            val factor = RETRY_FACTORS[attempt.coerceAtMost(RETRY_FACTORS.lastIndex)]
            if (attempt == 0) ui.status("▶ $progress: $label")
            else ui.status("⚠ Retry $attempt/$retries: $label (drag didn't register)…")
            execute(detected, state, moves, (settings.dragDurationMs * factor).toLong())
            // exits trigger a longer animation in the game
            service().pause(settings.stepDelayMs + if (moves.last().isExit) EXIT_EXTRA_DELAY_MS else 0)

            val result = verify(detected, state, expected)
            if (result != MoveResult.Unchanged) return result
            Log.w(TAG, "board unchanged after $label (attempt ${attempt + 1})")
        }
        return MoveResult.Unchanged
    }

    /**
     * Watches the screen until it shows the [expected] board. Anything else may be an animation that is still
     * running (blocks shrinking through a gate, a block snapping into place), so it only counts once it stood
     * still for [STABLE_MS], or after [VERIFY_TIMEOUT_MS]. Deciding on the first odd screenshot made the bot
     * throw its plan away and solve again every few moves.
     */
    private suspend fun verify(detected: DetectedBoard, before: BoardState, expected: BoardState): MoveResult {
        val start = service().now()
        var last: BoardState? = null
        var since = start
        while (true) {
            val seen = (scan(playing = detected, quick = true) as? Scan.Found)?.detected?.boardState
            val now = service().now()
            if (seen != null && seen.sameCellColorsAs(expected)) return MoveResult.Matched
            if (seen == null || last?.sameCellColorsAs(seen) != true) { last = seen; since = now }
            val stable = seen != null && now - since >= STABLE_MS
            if (stable && seen.sameCellColorsAs(before)) return MoveResult.Unchanged
            if (stable || now - start >= VERIFY_TIMEOUT_MS) break
            service().pause(POLL_MS)
        }
        // not what was planned: look again with the full detection, which also notices that the board is gone
        val full = (scan(playing = detected) as? Scan.Found)?.detected ?: return MoveResult.Lost
        return when {
            full.boardState.sameCellColorsAs(expected) -> MoveResult.Matched
            full.boardState.sameCellColorsAs(before) -> MoveResult.Unchanged
            else -> MoveResult.Changed(full)
        }
    }

    /** Step: capture → detect → solve → execute and verify only the next move. */
    suspend fun step() {
        val plan = analyze() ?: return
        if (!plan.result.solved) return
        val moves = plan.result.moves
        val move = moves.firstOrNull() ?: return
        val state = plan.detected.boardState
        val expected = state.apply(move)
        when (val r = performVerified(plan.detected, state, listOf(move), "Step", retries = STEP_RETRIES)) {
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
                    else if (iceCells(r.detected.boardState) < iceCells(state)) "🧊 Băng vỡ, bấm Step tiếp / Ice broke, press Step again"
                    else "⚠ Board changed unexpectedly — press Step to re-plan"
                )
            }
        }
    }

    /**
     * Auto: executes the plan move by move, verifying each one on screen. The move counter only
     * advances when the board is seen to match the expected result. Consecutive moves of one block are one
     * drag. After an unexpected result the plan is picked up again or, if that fails, the board is re-solved
     * (up to [maxReplans] times in a row, [MAX_TOTAL_REPLANS] in total). Drags that never register stop the bot with an explanation.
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
        var totalReplans = 0
        val failures = HashMap<Pair<BoardState, List<Move>>, Int>()
        var fewestLeft = Int.MAX_VALUE

        while (true) {
            coroutineContext.ensureActive()
            if (state.isSolved) { ui.board(detected, state, null); ui.status("🎉 Done ($done moves)"); return }
            if (idx >= moves.size) {
                // Only planned up to the ice (or something went wrong): see what the board looks like now.
                // The ice may still be breaking, so give it a moment when nothing else is left to do.
                if (++replans > maxReplans) { ui.status("⚠ Stopped after $maxReplans re-plans"); return }
                var looks = 0
                do {
                    if (looks > 0) service().pause(ICE_WAIT_MS)
                    plan = analyze() ?: return
                } while (!plan.result.solved && plan.detected.boardState.hasIce && ++looks < ICE_LOOKS)
                if (!plan.result.solved) return
                detected = plan.detected; state = detected.boardState; moves = plan.result.moves; idx = 0
                continue
            }

            val rest = moves.subList(idx, moves.size)
            var length = Plans.strokeLength(rest)
            // the same drag went wrong from here before: do it in smaller parts
            if (state to rest.take(length).toList() in failures) length = 1
            if (cornerFailures >= MAX_CORNER_FAILURES && hasCorner(rest.take(length))) length = 1
            val stroke = rest.take(length).toList()
            val move = stroke.first()
            ui.board(detected, state, move)
            val progress = "${done + 1} (${idx + 1}/${moves.size})"
            val retries = if (length > 1) 0 else AUTO_RETRIES
            val r = performVerified(detected, state, stroke, progress, retries)
            if (hasCorner(stroke)) cornerFailures = if (r is MoveResult.Matched) 0 else cornerFailures + 1
            if (r is MoveResult.Unchanged || r is MoveResult.Changed) {
                val times = (failures[state to stroke] ?: 0) + 1
                failures[state to stroke] = times
                if (r is MoveResult.Unchanged && length > 1) continue
                if (times > MAX_SAME_FAILURES) { // going back and trying the same thing for ever helps nobody
                    remaining = null
                    ui.status("❌ ${stroke.joinToString(" → ")} sai $times lần, có thể đọc nhầm khối / went wrong $times times, maybe a misread block")
                    return
                }
            }
            when (r) {
                MoveResult.Matched -> {
                    state = stroke.fold(state) { b, m -> b.apply(m) }
                    idx += length; done += length
                    if (moves.size - idx < fewestLeft) { fewestLeft = moves.size - idx; replans = 0 } // real progress
                    remaining = Remaining(state, moves.drop(idx))
                }
                MoveResult.Unchanged -> {
                    remaining = null
                    ui.board(detected, state, move)
                    ui.status("❌ $move didn't move after ${AUTO_RETRIES + 1} tries — đọc nhầm khối hoặc kéo quá nhanh / misread block or drag too fast")
                    return
                }
                MoveResult.Lost -> {
                    val expected = stroke.fold(state) { b, m -> b.apply(m) }
                    ui.board(detected, expected, null)
                    ui.status(if (expected.isSolved) "🎉 Level complete (${done + length} moves)" else "⚠ Board not visible — stopped")
                    return
                }
                is MoveResult.Changed -> {
                    done++ // the board did change, so something was moved
                    val now = r.detected
                    if (now.boardState.isSolved) { ui.board(now, now.boardState, null); ui.status("🎉 Done ($done moves)"); return }
                    // A stripped outer layer is progress even if the inner block ended up somewhere else
                    val thawed = iceCells(now.boardState) < iceCells(state)
                    val layerStripped = now.boardState.blocks.count { it.inner != null } < state.blocks.count { it.inner != null }
                    if ((!layerStripped && !thawed && ++replans > maxReplans) || ++totalReplans > MAX_TOTAL_REPLANS) { ui.status("⚠ Stopped after $maxReplans re-plans"); return }
                    val resumed = if (thawed) null else withContext(Dispatchers.Default) {
                        Plans.resume(state, rest.toList()) { it.sameCellColorsAs(now.boardState) }
                    }
                    if (resumed != null) {
                        Log.i(TAG, "unexpected board after $stroke, plan resumed:\n${resumed.state.toAscii()}")
                        state = resumed.state; moves = resumed.moves; idx = 0
                        remaining = Remaining(state, moves)
                        continue
                    }
                    Log.i(TAG, "unexpected board after $stroke, re-planning:\n${now.boardState.toAscii()}")
                    ui.status(if (thawed) "🧊 Băng vỡ, tính tiếp / Ice broke, planning on…" else "🔁 Board differs from plan — re-solving…")
                    plan = solve(now, quickSolver)
                    if (!plan.result.solved) return
                    detected = plan.detected; state = detected.boardState; moves = plan.result.moves; idx = 0
                }
            }
        }
    }

    private fun iceCells(b: BoardState): Int = b.blocks.filter { it.color == BlockColor.ICE }.sumOf { it.cells.size }

    private fun hasCorner(moves: List<Move>): Boolean = moves.zipWithNext().any { (a, b) ->
        val vertical = b.exitEdge?.isHorizontalEdge ?: (b.dr != 0)
        (a.dr != 0) != vertical
    }

    companion object {
        private const val TAG = "FarmBlockBot"
        private const val EXIT_EXTRA_DELAY_MS = 250L
        private const val ICE_WAIT_MS = 700L
        private const val ICE_LOOKS = 4
        private const val POLL_MS = 60L // plus the system's minimum interval between screenshots
        private const val STABLE_MS = 600L
        private const val VERIFY_TIMEOUT_MS = 3_500L
        private const val MAX_CORNER_FAILURES = 2
        private const val MAX_TOTAL_REPLANS = 30
        private const val MAX_SAME_FAILURES = 2
        private const val AUTO_RETRIES = 2
        private const val STEP_RETRIES = 1

        /** Drag-duration multipliers for the first attempt and each retry. */
        private val RETRY_FACTORS = floatArrayOf(1.0f, 1.4f, 1.7f)
    }
}
