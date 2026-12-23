# Chess Study Assistant (Android, offline) — for the chess.com mobile app

An offline chess study and puzzle helper for Android, made for the chess.com mobile app.

- Screen capture with `MediaProjection` (Android 14+ foreground service).
- Finds the chess.com board on the screen automatically (green, brown and blue board themes)
  and snaps the frame to it. A manual frame is still there when the board is not found.
- Reads the 64 squares with bundled chess.com piece sprites (neo, classic, wood and glass sets).
  No model download, no network.
- Built-in pure Kotlin chess engine with a UCI-style wrapper (`position fen ...`,
  `go depth 12` -> `bestmove e2e4`).
- Floating overlay: a draggable bubble that shows the best move, and a touch-through layer
  that highlights the piece to move and the square to move it to (no arrow, no text at the top).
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
5. Scanning is on by default and runs every 3 seconds. Each scan hides the overlays for about
   half a second, takes a fresh screen frame, finds the board, reads the pieces, and runs the
   engine. The bubble shows the piece and the move (for example ♖ d7→d8). Two squares light up
   on the board: the piece to move and the square to move it to.
6. Auto calibration: the board side (White/Black at bottom) and the side to move are found
   from the pieces (home ranks) and from whose piece just moved. You can still set them by
   hand with **Side to move** / **Board** buttons.
7. Turn scanning off with the **Scan every 3 seconds** switch in the app, or tap the bubble.
   Drag the bubble anywhere on the screen. Only the bubble takes touches; the board stays
   fully usable, so touches on the board go to the chess.com app.

## Classifier

`board/TemplateClassifier.kt` (`ChessComClassifier`) matches each square against the bundled
chess.com sprites in `assets/pieces`. It builds the expected square from the sprite over the
square's own background color, tries small offsets for grid misalignment, and keeps the best
fit. `HeuristicClassifier` in `board/BoardDetector.kt` is a simple fallback if the assets are
missing. The engine is pure Kotlin (`engine/ChessEngine.kt`), so no native libraries are needed.
