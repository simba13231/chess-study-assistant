# Chess Study Assistant (Android, offline) — for the chess.com mobile app

An offline chess study and puzzle helper for Android, made for the chess.com mobile app.

- Screen capture with `MediaProjection` (Android 14+ foreground service).
- Finds the chess.com board on the screen automatically (green, brown and blue board themes)
  and snaps the frame to it. A manual frame is still there when the board is not found.
- Reads the 64 squares with bundled chess.com piece sprites (neo, classic, wood and glass sets).
  No model download, no network.
- Built-in pure Kotlin chess engine with a UCI-style wrapper (`position fen ...`,
  `go depth 12` -> `bestmove e2e4`).
- Floating overlay: a draggable ♟ button, a touch-through frame, and an arrow view that draws
  the best move on top of the chess.com app.
- No runtime downloads. All code, sprites and the engine are inside the APK.

## Build without a PC

1. Push to `main` on GitHub, or open the Actions tab and run **Build debug APK**.
2. The workflow builds the debug APK and uploads it to the `latest` release.
3. The APK is in the repo root as `chess-study-assistant.apk` (the workflow commits it after every build) and on the Releases page.

Local build needs Android SDK and JDK 17: `gradle :app:assembleDebug`.

## How to use it with the chess.com app

1. Install the APK and open **Chess Study Assistant**.
2. Tap **1. Allow floating overlay** and allow "Display over other apps".
3. Tap **2. Start screen capture** and allow screen recording.
4. Open the chess.com app and start a game or puzzle.
5. Auto scan is on. It checks the screen about once a second without hiding the overlays.
   When the board changes, it hides its overlays for half a second, takes a fresh screen frame,
   finds the board, snaps the cyan frame to it, reads the pieces, runs the engine, and draws an
   arrow for the best move. Status text (FEN and best move) shows at the top.
6. Auto calibration: the board side (White/Black at bottom) and the side to move are found
   from the pieces (home ranks) and from whose piece just moved. You can still set them by
   hand with **Side to move** / **Board** buttons, or tap the floating ♟ button to scan now.
7. Touches on the board go to the chess.com app. The cyan frame only takes touches when you
   unlock it: long-press ♟ (or use **Unlock or lock frame for dragging** in the app). Then drag
   the frame or its bottom-right handle. Lock it again before you play.

## Classifier

`board/TemplateClassifier.kt` (`ChessComClassifier`) matches each square against the bundled
chess.com sprites in `assets/pieces`. It builds the expected square from the sprite over the
square's own background color, tries small offsets for grid misalignment, and keeps the best
fit. `HeuristicClassifier` in `board/BoardDetector.kt` is a simple fallback if the assets are
missing. The engine is pure Kotlin (`engine/ChessEngine.kt`), so no native libraries are needed.
