# CLAUDE.md — AI handoff for `farmblock`

Read this before changing anything. It applies to every AI agent (Claude Code, Gemini, Codex, …).
Android app `com.farmblock.bot`: captures the Farm Block puzzle screen, detects the board (HSV vision),
solves it (A*), and plays the moves with Accessibility drag gestures from a floating overlay panel.
User-facing strings are bilingual **Vietnamese / English** — keep both.

## Build & test

```bash
export JAVA_HOME="C:\Program Files\Android\openjdk\jdk-21.0.8"   # JDK 17+
export ANDROID_HOME="C:\Users\huyng\AppData\Local\Android\Sdk"     # needs platform android-36
./gradlew clean test assembleDebug
# -> app/build/outputs/apk/debug/app-debug.apk
```

- `local.properties` (`sdk.dir=...`) is machine-local and not committed.
- minSdk 30 (accessibility `takeScreenshot`), target/compileSdk 36, Kotlin, JVM 17.
- Unit tests are plain JVM (`app/src/test`) with `unitTests.isReturnDefaultValues = true`, so Android
  framework calls return 0/null there. Keep solver/vision/update logic pure Kotlin so it stays testable.
  `org.json` is a real `testImplementation` dependency because android.jar only ships stubs.
- `BoardDetectorTest` reads `docs/reference_level9.jpg` and `docs/bug_level9_phone_overlay.jpg` (real phone
  screenshot with the debug overlay on) and `docs/bug_level9_timeout_after_2_steps.jpg`; don't move/rename them.
- Always run the full command above and confirm all tests pass before claiming a change is done.

## Architecture map (`app/src/main/java/com/farmblock/bot/`)

| Path | Role |
|---|---|
| `solver/` | `Models.kt` (`BoardState`, `Block`, `Gate`, `Move`, `sameLayoutAs`, `canEverExit`), `PuzzleSolver` (anytime: fast weighted A* first, then beam search to shorten it; exit-first pruning), `SampleLevels.level9()` |
| `vision/` | `BoardDetector` (screenshot → `DetectedBoard`), `ColorClassifier`, `DebugRenderer`, `PixelImage` |
| `service/BotAccessibilityService` | `takeScreenshot` + `drag()` via `dispatchGesture` |
| `service/BotEngine` | closed-loop pipeline: capture → detect → solve → drag → verify |
| `service/OverlayService` | foreground service: floating control panel + full-screen debug overlay |
| `update/AppUpdater` | GitHub Releases check, SemVer compare, APK download, install via FileProvider |
| `MainActivity` | permissions, settings, screenshot test, sample level, version + update UI |
| `BotSettings` | SharedPreferences (grid spec, drag duration, step delay, debug overlay) |

## Critical "Do Not Break" invariants

These each fixed a real bug. Do not "simplify" them away.

1. **`BotAccessibilityService.drag()` uses ONE continuous `StrokeDescription` in ONE `dispatchGesture()` call.**
   Never split it into a hold stroke + `continueStroke()` or several gestures. Why: the game handles
   pointer-down → move → up as one drag. With split/continued strokes it lost the drag, so blocks did
   not move or snapped back.

2. **`OverlayService` window opacity stays `<= 0.8f` for any window that touches pass through, and touch
   is disabled during drags.** Why: on Android 12+ the system blocks touches (including injected gestures)
   that pass through another app's window whose window `alpha` is above
   `InputManager.MAXIMUM_OBSCURING_OPACITY_FOR_TOUCH` (0.8). So the full-screen debug layer keeps
   `LayoutParams.alpha = MAX_PASS_THROUGH_ALPHA (0.8f)` + `FLAG_NOT_TOUCHABLE`. `beforeGesture()` hides the
   debug view and makes the panel `FLAG_NOT_TOUCHABLE` at alpha 0.8. `afterGesture()` restores them.
   `beforeCapture()` sets view alpha to 0 so the overlay doesn't appear in screenshots. (View alpha is a
   separate thing from window `LayoutParams.alpha`; the 0.8 limit applies to the window alpha.)

3. **`BotEngine` stays closed-loop.** After every drag: capture → detect → compare with `sameCellColorsAs`
   against the expected state (matched) and the previous state (unchanged → retry with a longer drag),
   and re-solve from what is actually on screen if it's something else. Never play a precomputed move list
   blind. Why: animations, missed drags and detection noise made open-loop playback get out of sync and
   drag the wrong blocks. `BotEngine.remaining` lets Step continue the previous plan without re-solving, but
   only when the fresh capture shows exactly the expected board; keep that check.

4. **Level 9 (`docs/reference_level9.jpg`) is 7 cols × 8 rows (`7x8`), not 6×6.** Grid specs are
   `cols x rows`. Tests and `SampleLevels.level9()` depend on this.

5. **Auto-update = GitHub Releases of `Yuhnusfuii/farmblock`.**
   - Checks `https://api.github.com/repos/Yuhnusfuii/farmblock/releases/latest`. It installs the first
     `.apk` asset if `tag_name` is newer than `BuildConfig.VERSION_NAME` (`AppUpdater.isNewerVersion`).
   - Tags MUST be SemVer `vX.Y.Z` and match `versionName`. **Bump both `versionCode` and `versionName`**
     in `app/build.gradle.kts` for every release, or Android will refuse the downgrade/same-code install.
   - Needs `INTERNET` + `REQUEST_INSTALL_PACKAGES` and the `FileProvider`
     (`${applicationId}.fileprovider`, `res/xml/file_paths.xml` → `cache-path updates/`). APK is saved to
     `cacheDir/updates/farmblock-update.apk`. If you change that path, change `file_paths.xml` too.
   - If "Install unknown apps" isn't allowed, `installApk` opens `ACTION_MANAGE_UNKNOWN_APP_SOURCES`.
     `MainActivity.onResume` finishes the install via `pendingInstall`.
   - **In-place upgrades require the same signing key.** No release `signingConfig` exists yet, so debug
     builds are signed with the debug keystore of the machine that built them. APKs from different machines
     can't upgrade each other. Keep one keystore for all published releases, and never commit it or its
     passwords.

6. **`PuzzleSolver` finds a solution FIRST (weighted A*), then improves it within `improveMs`.** Never go
   back to running the optimal A* first with a big state budget. Why: on level 9 that phase alone took
   ~5 s on a desktop JVM and >20 s on phones, so the bot showed "Timeout after 20000ms" on solvable boards.
   Boards where a block can never reach a matching gate (`BoardState.unexitableBlocks()`) are rejected
   instantly instead of searched until the timeout.

7. **Arrow (`<->`) detection is relative to the block's body color, searches the WHOLE block and matches the
   arrow's silhouette (`arrowMatch`).** Icon pixels = saturation well below the body's (`ARROW_REL_S`) and
   not darker. Why: the cyan arrow is tinted (S≈0.47) and was missed by a fixed white threshold; on level 14
   the arrows are not at the block centroid; the animals' white eyes have a similar size, only the shape
   differs. `BoardDetector.repairConstraints` drops an arrow that would make a block unable to ever exit.

8. **`BoardDetector.hasSeam` looks for a shallow but STRAIGHT dark line in a wide band (±0.26 cell) around
   the grid line.** It must be dark at the same offset on nearly every scan line. Why: seams between touching
   same-colored blocks are only ~13-20% darker, and perspective shifts them up to ~0.18 cell off the uniform
   grid; a deep-dip rule or a narrow band merges blocks → unsolvable. Per-line minima are not enough either:
   the animal faces also contain dark pixels. Brightness = mean RGB, because HSV value saturates on light
   colors (two touching light blue blocks, level 19). It is relative to the DARKER side of the boundary: the
   pale patch on one arm of an L made the plain body look like a seam (`docs/bug_level24_notch_top.jpg`). `detectionDoesNotDependOnResolution` guards the margins.
   Tests: `docs/bug_level9_timeout_after_2_steps.jpg`,
   `docs/bug_level13_touching_blocks.jpg`.

9. **Grid size defaults to `Auto`, and a manual size is only a preference** (`BoardDetector.detect` falls back
   to auto when it doesn't fit). During a level `BotEngine` pins the size with `detectExact`. Why: levels have
   different sizes; a `7x8` left over from level 9 made level 10 (6x6) fail with "No gate reachable".
   Test: `docs/bug_level10_colors.jpg`. `autoGrid` only accepts nearly square cells (`MIN_SQUARENESS`):
   edges of inner layers made level 19 (6x9) look like 6x10. Test: `docs/bug_level19_layers_greens.jpg`.

10. **Light and dark blue / green are different colors** (`LIGHT_BLUE`, `LIGHT_GREEN`): blue splits by hue
    (~209 vs ~230), green by brightness because gates and blocks have different hues. Why: on level 14 a dark
    blue block was dragged at the light blue gate. Test: `docs/bug_level14_colors_arrows.jpg`.

11. **Two-layer blocks (`Block.inner`, level 15+): the outer color exits first, then the same shape in the
    inner color stays on the board and needs its own gate.** Assumed to stay touching the gate's edge
    (`BoardState.apply`), not yet confirmed in the game; if it stops elsewhere `BotEngine` re-plans, and a
    stripped layer doesn't count towards `maxReplans`. Exit-first pruning must NOT be applied to stripping a
    layer (the inner block can get in the way). The inner shape is drawn at ~0.6 scale, often off-center:
    `BoardDetector.findLayers` paints it over with the outer color before cells are classified.
    Test: `docs/bug_level15_layered_blocks.jpg`.

12. **Side gates are sampled along the leaning edge of the board (`EDGE_LEAN`), not in a vertical strip.** Why:
    the board is drawn in perspective; at the bottom rows a vertical strip hits the blocks instead of the
    gate, so level 19 lost one row of the purple gate on the phone although the fixture passed. Check
    margins, not just pass/fail (`gatesSurviveSmallBoardRectErrors`).

13. **Boards can have notches: grid cells showing grass/frame are `BlockColor.WALL`, a fixed block** (level 20).
    Read as empty floor, the bot dragged a block into the frame ("didn't move after 3 tries"). Decided by the
    share of grass + frame wood (`offBoardShare`), NOT by majority color: a cell outside can contain a gate.
    Test: `docs/bug_level20_notched_board.jpg`.

14. **Boards can have any outline and gates on inner edges** (level 23, a diamond). `Gate.line` is the row/column
    in front of the gate (`Gate.BORDER` = edge of the bounding grid); a block only exits when it is on the
    board's side of that line, and an inner layer stays there. Never assume a gate is at the grid border: use
    `Gate.lastLine` / `BoardState.exitLine`. `findBoardRect` uses the outline of the connected board-colored
    area when the "long run per row" rule disagrees with it. Inner gates are sampled 0.19-0.33 cell beyond the
    edge, because blocks stick out up to ~0.17 cell (level 20 got a fake gate). `exitDistances` (slides to a gate
    around walls and stones) is both the solver's heuristic and the "can never exit" check.
    Tests: `docs/bug_level23_diamond_board.jpg`, `BoardShapesTest` (mirrored screenshots and drawn boards with
    holes, U/L/plus shapes, stairs), `irregularBoardsMatchBruteForce`. Not supported: a fence between two
    adjacent board cells without a missing cell in between (none seen).

15. **An odd screenshot is not a changed board.** `BotEngine.verify` only believes a board that differs from the
    plan once it stood still (`STABLE_MS`), and then `Plans.resume` picks the plan up again (block stopped a cell
    short, went out by itself) before anything is solved anew. Why: judging one screenshot taken during an
    animation made the bot solve again every few moves, and levels ran out of time. Checks after a drag use
    `BoardDetector.follow` (only cells, ~12x faster than a full detection); a mismatch is confirmed by the full one.
    `WholeLevelTest` plays whole solutions on edited screenshots.

16. **Consecutive moves of one block are one drag** (`Plans.strokeLength`, still ONE `StrokeDescription`, see 1).
    `Plans.groupByBlock` reorders solutions for that. After 2 failed drags around a corner the bot goes back to one
    drag per move. Not confirmed on a phone yet. The engine's solver (`fewestDrags`) minimizes drags, not
    slides (`dragBeam`: one step = a block goes anywhere it can reach): level 20 went from 43 to 24 drags.

17. **Frozen blocks are `BlockColor.ICE`** (level 25, "Secret Block"): fixed, color hidden; the number on them falls
    when other blocks leave, at 0 an ordinary block appears. The bot doesn't read the number. `PuzzleSolver` treats
    ice as an obstacle and plans every exit possible around it ("Solved up to the ice", `solveAroundIce`);
    `BotEngine` looks again when the ice breaks (not counted as a re-plan) or the plan ends. So `solved` does not
    mean the board ends up empty when `hasIce`, and `canEverExit` must ignore ice. `docs/level25_ice_restored.jpg` is
    a brightened popup screenshot with painted-in parts, NOT a clean one: replace it when a clean one is available.

18. **Drag points come from `DetectedBoard.toScreen` (perspective), never from the uniform grid.** The uniform grid
    is up to 0.3 cell off; in the simulation drags around corners then jam (level 20: 61 drags instead of 24).
    A user saw blocks go back and forth on level 27; that was NOT reproduced, this is the likely cause together with
    plans that needed 46 drags (now 28). `DragShape` lingers at corners. A drag that failed from the same board more than `MAX_SAME_FAILURES` times stops the bot
    instead of looping.

19. **`BoardDetector.detect` returns null below `MIN_CONFIDENCE`**: popups have a big frame too, and "time up"
    (`docs/popup_time_up.jpg`) was read as a board. It contains buttons that cost money: never drag on it.

20. **`analyzeGrid` works on a flattened picture (`Perspective.flatten`)**, and `autoGrid` measures along the same
    perspective lines (averages per line, so a grid with twice the lines doesn't win). Lines in the middle are off an
    even grid by 0.1 cell on 7 rows but 0.27 on 12: level 30 (8x12) was read as 8x11. Don't sample `screen` with
    even-grid coordinates. Test: `docs/bug_level30_big_ice_board.jpg` (also the first real picture of ice).

21. **With ice on the board, plan quickly** (`solveAroundIce`: partial `dragBeam`, stops when it finds nothing
    better): the first ice breaks after a few exits and everything is planned again. The full search took 20 s.

22. **Timing defaults are tuned for timed levels (`BotSettings` `drag_ms_v2` = 250 ms, `delay_ms_v2` = 150 ms,
    `DragShape.PX_PER_MS` = 2.4, `BotEngine` `EXIT_EXTRA_DELAY_MS` = 120 ms, `STABLE_MS` = 400 ms,
    `OverlayService` capture hide delay = 60 ms).** `verify()` already handles mid-animation frames by polling,
    so long pre-capture sleeps only waste timer budget; failed drags automatically retry at 1.4x/1.7x.

`BotEngineTest` plays whole levels with the real engine on a simulated game (`BotEngine.Device`). Use it to
reproduce loops and timing problems; its physics are an assumption, so it doesn't replace a phone.

## Release checklist

1. Bump `versionCode` (+1) and `versionName` (`X.Y.Z`) in `app/build.gradle.kts`.
2. `./gradlew clean test assembleDebug` (or a signed `assembleRelease` with the consistent keystore).
3. Create GitHub release tag `vX.Y.Z` and attach the APK (`*.apk`) as an asset. Its body = release notes shown in-app.

## Conventions

- Bilingual strings (`"Tiếng Việt / English"`) in `res/values/strings.xml`.
- Blocking I/O only on `Dispatchers.IO`/`Default`. UI work in `lifecycleScope` on Main.
- Commit style: Conventional Commits (`feat:`, `fix:`, …).
