# Chess Study Assistant (Android, offline)

An offline chess study and puzzle helper for Android.

- Screen capture with `MediaProjection` (Android 14+ foreground service).
- Draggable and resizable transparent calibration frame to line up the 8x8 board.
- Board split into 64 squares and converted to a FEN string with a pluggable classifier interface.
- Built-in pure Kotlin chess engine with a UCI-style wrapper (`position fen ...`, `go depth 12` -> `bestmove e2e4`).
- Floating overlay button and arrow view. The app never posts or sends anything.
- No runtime downloads. All code and the engine are inside the APK.

## Build without a PC

1. Push to `main` on GitHub, or open the Actions tab and run **Build debug APK**.
2. The workflow builds the debug APK and uploads it to the `latest` release.
3. Download `chess-study-assistant.apk` from the Releases page.

Local build needs Android SDK and JDK 17: `gradle :app:assembleDebug`.

## How to use

1. Install the APK and open **Chess Study Assistant**.
2. Tap **1. Allow floating overlay** and allow "Display over other apps".
3. Tap **2. Start screen capture** and allow screen recording.
4. Open the chess app or puzzle. Drag the cyan square onto the board. Drag its bottom-right corner to resize.
5. Pick **Side to move: White/Black**.
6. Tap the floating ♟ button. The bot captures the board, builds the FEN, runs the local engine, and draws an arrow for the best move. Status text (FEN and best move) shows at the top.

## Classifier

`board/BoardDetector.kt` has `PieceClassifier` and a simple `HeuristicClassifier` placeholder. To use a trained model, add an ONNX Runtime or LiteRT classifier that implements `PieceClassifier`, bundle the model in `assets/`, and swap it in `CaptureService.classifier`. The engine is pure Kotlin (`engine/ChessEngine.kt`), so no native libraries are needed.
