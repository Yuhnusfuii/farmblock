# Farm Block Bot (`com.farmblock.bot`)

Android helper that **sees** a Farm Block / Color Block Jam board (screenshot + HSV color detection),
**solves** it with a fast A* search, and **plays** the solution with drag gestures through an
Accessibility Service, controlled from a floating panel.

Bot Android tự nhận diện bàn chơi Farm Block, tìm lời giải và tự kéo các khối ra đúng cổng màu.

> ⚠ Reference level: `docs/reference_level9.jpg` (“Cấp độ 9”) is a **7 columns × 8 rows** grid, not 6×6.
> The grid size is detected automatically (**Auto**, default); a manual size that does not fit is ignored.

---

## 1. Build

Requirements: JDK 17+ (tested with `C:\Program Files\Android\openjdk\jdk-21.0.8`), Android SDK with
platform `android-36`.

```bash
export JAVA_HOME="C:\Program Files\Android\openjdk\jdk-21.0.8"
export ANDROID_HOME="C:\Users\huyng\AppData\Local\Android\Sdk"
./gradlew test            # solver + vision unit tests (vision test uses docs/reference_level9.jpg)
./gradlew assembleDebug   # -> app/build/outputs/apk/debug/app-debug.apk
```

`local.properties` must contain `sdk.dir=...` (not committed).

## 2. Install / Cài đặt

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Or copy `app-debug.apk` to the phone and open it (allow “Install unknown apps”).
Requires **Android 11 (API 30)** or newer (needed for accessibility screenshots).

### Auto-update / Tự động cập nhật

The app checks [GitHub Releases](https://github.com/Yuhnusfuii/farmblock/releases) once at launch (in the
background) and from **Check for updates / Kiểm tra cập nhật** in the *Updates* card. If a newer `vX.Y.Z`
tag exists, it shows the release notes and **Download & Install / Tải & Cài đặt**, which downloads the
attached APK with progress and opens the system installer. The first time, Android asks you to allow
*Install unknown apps* for Farm Block Bot. Updating in place only works if the new APK is signed with the
same key as the installed one.

To publish: bump `versionCode`/`versionName` in `app/build.gradle.kts`, build, then create a release tagged
`vX.Y.Z` with the `.apk` attached.

## 3. Grant permissions / Cấp quyền

Open **Farm Block Bot**:

1. **Overlay / Hiển thị trên ứng dụng khác** → tap *Grant* → enable *Allow display over other apps*.
2. **Accessibility / Trợ năng** → tap *Open settings* → *Installed apps / Ứng dụng đã cài đặt* →
   **Farm Block Bot** → turn **On** → *Allow*.
   - On Android 13+ for sideloaded APKs, if the switch is greyed out: *Settings → Apps → Farm Block Bot →
     ⋮ (top-right) → Allow restricted settings*, then try again.
3. Allow notifications (used for the foreground-service notification that keeps the panel alive).

Both cards should show ✅.

## 4. Use / Sử dụng

1. In **Settings / Cài đặt** keep the grid size on `Auto` (default) or pick one (`6x6`, `5x5`, `7x7`, `8x8`, `7x8`),
   drag duration and step delay. (Slower values are more reliable with the game's animations.)
2. *Optional:* **Test on screenshot / Thử trên ảnh chụp** → pick a screenshot of the game. The app shows
   the detected grid, block IDs, gates, the first move arrow and the full move list. Use this to pick the
   right grid size. **Sample level 9** runs the solver on the hand-encoded reference level.
3. Tap **Start floating bot / Bật bot nổi**, then open Farm Block on the level.
4. Drag the panel by its `⠿` handle so it does **not** cover the board.
5. Buttons:
   - **▶ Auto** – capture → detect → solve → perform all moves (with the configured delay), then
     re-capture to verify (re-plans up to 3 rounds).
   - **⏭ Step** – capture → detect → solve → perform only the next move.
   - **⏹ Stop** – cancels the current run.
   - **🐞 On/Off** – debug overlay: detected grid, block IDs (`↔` = arrow block, `#` = stone), gates and
     the next move arrow. It is hidden automatically while a screenshot is taken.
   - **✕** – close the panel (also available from the notification).

The status line shows what the bot is doing (capturing, detecting, solving, move `i/n`, errors).

## 5. How it works

| Package | Contents |
|---|---|
| `solver/` | `BlockColor`, `AxisConstraint`, `Edge`, `Cell`, `Block`, `Gate`, `BoardState`, `Move`; `PuzzleSolver` (A* with exit-first pruning, canonical hashing of identical blocks, byte-packed state store, weighted-A* fallback); `SampleLevels.level9()` |
| `vision/` | `BoardDetector` (board box from non-grass rows/cols, frame ≈0.39 cell, auto grid via edge alignment, HSV cell voting, connected components + seam split, white `<->` arrow detection, gate strip sampling), `ColorClassifier`, `DetectedBoard`, `DebugRenderer` |
| `update/` | `AppUpdater` (GitHub Releases check, SemVer compare, APK download, FileProvider install) |
| `service/` | `BotAccessibilityService` (`takeScreenshot`, single-stroke `dispatchGesture` drag), `BotEngine` (pipeline), `OverlayService` (floating panel + debug overlay, foreground service) |

Rules implemented: a block slides any number of free cells (only horizontally for `<->` blocks); stones
never move; a block exits through a gate of the same color when every cell lies within the gate span and
the straight path to the border is clear.

## 6. Troubleshooting

- **Board not found / wrong grid** – use *Test on screenshot*, try *Auto* or the exact `cols x rows`.
- **Blocks don't move** – increase *Drag duration* (e.g. 400–600 ms) and *Step delay*.
- **Moves go out of sync** – press Stop, then Step a few times (each Step re-detects the board).
- **Screenshot failed** – Android limits screenshot frequency; the bot retries automatically.
