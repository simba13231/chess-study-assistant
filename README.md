# Chess Study Assistant (Android, offline) — for the chess.com mobile app

An offline chess study and puzzle helper for Android, made for the chess.com mobile app.

- Screen capture with `MediaProjection` (Android 14+ foreground service).
- Finds the chess.com board on the screen automatically (green, brown and blue board themes),
  fits the 8x8 grid to the board and snaps the frame to it. If the board is not found, it
  always scans a hardcoded chess.com board box (full screen width, square, top at 31.4% of
  the screen height), so scanning never stops on "no board".
- Reads the 64 squares with bundled chess.com piece sprites (neo, classic, wood and glass sets).
  No model download, no network.
- Built-in pure Kotlin chess engine with a UCI-style wrapper (`position fen ...`,
  `go depth 12` -> `bestmove e2e4`).
- Floating overlay: a small draggable bubble that shows the best move for your color, and a
  touch-through layer that highlights the piece to move and the square to move it to (no arrow,
  no text at the top). The bubble stays on screen and has no scan button.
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
5. Scanning is on by default and runs every 3 seconds. Each scan hides the square highlights
   for a moment, takes a fresh screen frame, finds the board, fits the 8x8 grid to the board,
   reads the pieces, and runs the engine. The small bubble shows your piece and move (for
   example ♖ d7→d8) and stays on screen all the time. Two squares light up on the board: the
   piece to move and the square to move it to.
6. Auto calibration: the board grid is fitted to the board on screen. The board side
   (White/Black at bottom) comes from the pieces (home ranks). Your color is the color at
   the bottom of the board. The side to move comes from whose piece just moved, and the
   engine only shows moves for your color. When it is the opponent's turn, no move is shown.
   You can still set the side and the board side by hand with the **Side to move** / **Board**
   buttons.
7. Turn scanning on or off with the **Scan every 3 seconds** switch in the app.
   Drag the bubble anywhere on the screen. The bubble has no scan button. Only the bubble
   takes touches; the board stays fully usable, so touches on the board go to the chess.com app.

## Classifier

`board/TemplateClassifier.kt` (`ChessComClassifier`) matches each square against the bundled
chess.com sprites in `assets/pieces`. It builds the expected square from the sprite over the
square's own background color, tries small offsets for grid misalignment, and keeps the best
fit. `HeuristicClassifier` in `board/BoardDetector.kt` is a simple fallback if the assets are
missing. The engine is pure Kotlin (`engine/ChessEngine.kt`), so no native libraries are needed.
