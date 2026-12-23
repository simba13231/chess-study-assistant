package com.chessstudy.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.chessstudy.assistant.board.BoardDetector
import com.chessstudy.assistant.board.ChessComBoardFinder
import com.chessstudy.assistant.board.ChessComClassifier
import com.chessstudy.assistant.board.HeuristicClassifier
import com.chessstudy.assistant.board.PieceClassifier
import com.chessstudy.assistant.engine.UciEngine
import com.chessstudy.assistant.engine.squareFromName
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

class CaptureService : Service() {

    companion object {
        const val ACTION_START = "com.chessstudy.assistant.START"
        const val ACTION_STOP = "com.chessstudy.assistant.STOP"
        const val ACTION_SET_SIDE = "com.chessstudy.assistant.SET_SIDE"
        const val ACTION_SCAN = "com.chessstudy.assistant.SCAN"
        const val ACTION_SET_SCAN = "com.chessstudy.assistant.SET_SCAN"
        const val ACTION_SET_FLIP = "com.chessstudy.assistant.SET_FLIP"
        const val ACTION_STATUS = "com.chessstudy.assistant.STATUS"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_WHITE = "white"
        const val EXTRA_FLIP = "flip"
        const val EXTRA_SCAN = "scan"
        const val EXTRA_STATUS = "status"
        private const val CHANNEL_ID = "chess_assistant"
        private const val NOTIF_ID = 4242
        private const val PREFS = "chess_assistant_prefs"

        /** Starting piece placement in engine order (index 0 = a8). */
        private const val START_PLACEMENT =
            "rnbqkbnr" + "pppppppp" + "........" + "........" +
                "........" + "........" + "PPPPPPPP" + "RNBQKBNR"

        /** The screen is scanned once every 3 seconds while scanning is on. */
        private const val SCAN_INTERVAL_MS = 3000L

        /** Millisecond between the latest frame and the moment the overlays were hidden. */
        private const val HIDE_SETTLE_MS = 150L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val engine = UciEngine()
    // chess.com sprite matcher from the bundled assets; simple heuristic if assets are missing.
    private val classifier: PieceClassifier by lazy {
        ChessComClassifier.load(assets) ?: HeuristicClassifier()
    }
    private val latestFrame = AtomicReference<Bitmap?>(null)
    private val frameTime = AtomicLong(0L)

    // Scan state.
    @Volatile private var autoOn = false
    @Volatile private var scanning = false
    @Volatile private var scanEnabled = true
    // Set while a scan waits for a capture frame taken after the highlights were hidden.
    @Volatile private var wantFreshFrame = false
    @Volatile private var freshFrom = 0L
    // Incremented for every capture session, so old callbacks do nothing.
    private var session = 0
    private var lastPlacement: String? = null
    private var lastPlacementFlipped = false

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var projectionCallback: MediaProjection.Callback? = null

    private var wm: WindowManager? = null
    private var highlightView: HighlightView? = null
    private var bubbleView: BubbleView? = null
    private var highlightParams: WindowManager.LayoutParams? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var screenW = 1080
    private var screenH = 1920
    private var lastFrameTime = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        OverlayState.whiteToMove = prefs.getBoolean("white", true)
        OverlayState.flipped = prefs.getBoolean("flipped", false)
        scanEnabled = prefs.getBoolean("scan_on", true)
        OverlayState.scanningOn = scanEnabled
        createChannel()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "Chess assistant", NotificationManager.IMPORTANCE_LOW)
        ch.description = "Screen capture for offline chess analysis"
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Chess assistant running")
            .setContentText("Scans every 3 seconds. The bubble shows your best move.")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseCapture()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SCAN -> {
                captureAndAnalyze()
            }
            ACTION_SET_SCAN -> {
                setScanning(intent.getBooleanExtra(EXTRA_SCAN, true))
            }
            ACTION_SET_FLIP -> {
                val flipped = intent.getBooleanExtra(EXTRA_FLIP, false)
                OverlayState.flipped = flipped
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("flipped", flipped).apply()
                // A manual change starts a new move-history track.
                lastPlacement = null
                refreshViews()
                val label = if (flipped) "Black at bottom" else "White at bottom"
                OverlayState.status = "Board: $label"
                broadcastStatus("Status: Board: $label")
            }
            ACTION_SET_SIDE -> {
                val white = intent.getBooleanExtra(EXTRA_WHITE, true)
                OverlayState.whiteToMove = white
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("white", white).apply()
                refreshViews()
                val label = if (white) "White to move" else "Black to move"
                OverlayState.status = label
                broadcastStatus("Status: $label")
            }
            ACTION_START -> {
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else 0
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_DATA)
                if (data == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                // Single instance: drop any earlier capture run before this one starts.
                releaseCapture()
                startCapture(resultCode, data)
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val mySession = ++session
        val metrics = screenMetrics()
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data) ?: run {
            broadcastStatus("Status: screen capture permission failed")
            stopSelf()
            return
        }
        projection = mp
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }
        projectionCallback = cb
        mp.registerCallback(cb, mainHandler)

        captureThread = HandlerThread("chess-capture").also { it.start() }
        val captureHandler = Handler(captureThread!!.looper)

        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                if (mySession != session) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (now - lastFrameTime < 400) {
                    // After hiding the highlights, accept the first frame that is new enough
                    // even if it comes sooner than the normal throttle.
                    if (!(wantFreshFrame && now >= freshFrom)) return@setOnImageAvailableListener
                    wantFreshFrame = false
                }
                lastFrameTime = now
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * screenW
                val paddedW = screenW + rowPadding / pixelStride
                val padded = Bitmap.createBitmap(paddedW, screenH, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(buffer)
                val frame = Bitmap.createBitmap(padded, 0, 0, screenW, screenH)
                padded.recycle()
                frameTime.set(now)
                val old = latestFrame.getAndSet(frame)
                // Recycle the old frame a bit later, so a reader thread that still holds it can copy it.
                if (old != null && old !== frame) {
                    mainHandler.postDelayed({
                        if (!old.isRecycled && old !== latestFrame.get()) old.recycle()
                    }, 1500L)
                }
            } catch (e: Exception) {
                broadcastStatus("Frame error: " + (e.message ?: e.javaClass.simpleName))
            } finally {
                image.close()
            }
        }, captureHandler)

        virtualDisplay = mp.createVirtualDisplay(
            "ChessCapture",
            screenW,
            screenH,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        )
        setupOverlay()
        autoOn = true
        autoHandler.removeCallbacksAndMessages(null)
        if (scanEnabled) {
            autoHandler.postDelayed(autoTick, 700L)
            broadcastStatus("Status: scanning every 3 seconds. Open a chess.com game.")
        } else {
            broadcastStatus("Status: scanning is off. Turn it on to scan.")
        }
    }

    @Suppress("DEPRECATION")
    private fun screenMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = manager.currentWindowMetrics.bounds
            dm.widthPixels = bounds.width()
            dm.heightPixels = bounds.height()
            dm.densityDpi = resources.displayMetrics.densityDpi
            return dm
        }
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    private fun overlayType(): Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun setupOverlay() {
        if (highlightView != null) return
        val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager
        OverlayState.highlightFrom = -1
        OverlayState.highlightTo = -1
        OverlayState.movePiece = ""
        OverlayState.moveText = ""
        OverlayState.status = "Looking for the board..."
        OverlayState.scanningOn = scanEnabled

        // Full-screen drawing layer. Not touchable, so every touch on the board reaches chess.com.
        val hv = HighlightView(this)
        val hp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        hp.gravity = Gravity.TOP or Gravity.START
        hp.x = 0
        hp.y = 0
        // Cover the status bar area too, so the view starts at screen y = 0.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            hp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            hp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        manager.addView(hv, hp)
        highlightView = hv
        highlightParams = hp

        // Small draggable bubble. It is the only touchable window.
        val size = bubbleSize()
        val bv = BubbleView(this) { dx, dy -> moveBubble(dx, dy) }
        val bp = WindowManager.LayoutParams(
            size, size, max(0, screenW - size - 16), (screenH * 0.30f).toInt(),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        bp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            bp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            bp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        manager.addView(bv, bp)
        bubbleView = bv
        bubbleParams = bp
    }

    private fun bubbleSize(): Int = (78 * resources.displayMetrics.density).toInt()

    private fun refreshViews() {
        highlightView?.invalidate()
        bubbleView?.invalidate()
    }

    private fun moveBubble(dx: Int, dy: Int) {
        val bp = bubbleParams ?: return
        val manager = wm ?: return
        bp.x = (bp.x + dx).coerceIn(0, max(0, screenW - bp.width))
        bp.y = (bp.y + dy).coerceIn(0, max(0, screenH - bp.height))
        try {
            bubbleView?.let { manager.updateViewLayout(it, bp) }
        } catch (e: Exception) {
            // Ignore.
        }
    }

    /** Keep the highlight layer in sync with the board rect that was found on screen. */
    private fun moveFrameTo(rect: RectF) {
        OverlayState.frame.set(rect.left, rect.top, rect.right, rect.bottom)
    }

    // ---------------------------------------------------------------- scan loop

    private val autoTick = object : Runnable {
        override fun run() {
            if (!autoOn) return
            if (scanEnabled && !scanning) {
                try {
                    captureAndAnalyze()
                } catch (e: Exception) {
                    scanning = false
                }
            }
            if (scanEnabled) autoHandler.postDelayed(this, SCAN_INTERVAL_MS)
        }
    }

    private fun setScanning(on: Boolean) {
        scanEnabled = on
        OverlayState.scanningOn = on
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("scan_on", on).apply()
        autoHandler.removeCallbacks(autoTick)
        if (!on) {
            scanning = false
            mainHandler.post {
                OverlayState.highlightFrom = -1
                OverlayState.highlightTo = -1
                OverlayState.movePiece = ""
                OverlayState.moveText = ""
                refreshViews()
            }
            broadcastStatus("Status: scanning is off. Turn it on with the switch in the app.")
        } else {
            if (autoOn) autoHandler.postDelayed(autoTick, 150L)
            broadcastStatus("Status: scanning every 3 seconds.")
        }
    }

    // ---------------------------------------------------------------- scan

    /**
     * Scan the screen now. The square highlights are hidden for a moment, so the
     * screen capture of the chess.com board contains no highlight pixels. The bubble and
     * the last move stay on screen the whole time, so they never disappear.
     */
    fun captureAndAnalyze() {
        if (scanning) return
        scanning = true
        val hideAt = System.currentTimeMillis()
        freshFrom = hideAt + HIDE_SETTLE_MS
        wantFreshFrame = true
        mainHandler.post {
            highlightView?.visibility = View.INVISIBLE
            refreshViews()
        }
        mainHandler.postDelayed({ grabCleanFrame(hideAt, 0) }, 220L)
    }

    private fun showOverlays() {
        highlightView?.visibility = View.VISIBLE
    }

    private fun grabCleanFrame(hideAt: Long, attempt: Int) {
        if (frameTime.get() < hideAt + HIDE_SETTLE_MS) {
            if (attempt < 20) {
                mainHandler.postDelayed({ grabCleanFrame(hideAt, attempt + 1) }, 80L)
                return
            }
        }
        wantFreshFrame = false
        showOverlays()
        val current = latestFrame.get()
        val full = if (current != null && !current.isRecycled) {
            try {
                current.copy(Bitmap.Config.ARGB_8888, false)
            } catch (e: Exception) {
                null
            }
        } else null
        if (full == null) {
            scanning = false
            mainHandler.post {
                OverlayState.status = "No screen frame yet"
                refreshViews()
                broadcastStatus("Status: No screen frame yet")
            }
            return
        }
        analyze(full)
    }

    private fun analyze(full: Bitmap) {
        worker.execute {
            try {
                // Auto find the board. If it is not found, always scan the hardcoded
                // chess.com board box, so the app never stops on "no board".
                val auto = ChessComBoardFinder.find(full)
                val frame = auto ?: ChessComBoardFinder.fallback(full.width, full.height)
                mainHandler.post { moveFrameTo(frame) }
                val squares = BoardDetector.readSquares(full, frame, classifier)
                full.recycle()
                if (!BoardDetector.isPlausible(squares)) {
                    postStatus("No chess position on screen yet.")
                    finishScan()
                    return@execute
                }

                // Auto calibration: pick the board side where the pieces stand on home ranks.
                val flipped = BoardDetector.autoFlipped(squares, OverlayState.flipped)
                val placement = BoardDetector.placement(squares, flipped)

                // My color is the color at the bottom of the board on screen.
                val playerWhite = !flipped

                // Auto side to move: compare with the last position and see whose piece moved.
                // The other color is to move. On the first scan, use the player's color,
                // except for a full starting position, where White always moves first.
                val prevPlacement = lastPlacement
                val whiteToMove: Boolean = if (prevPlacement == null || lastPlacementFlipped != flipped) {
                    if (placement == START_PLACEMENT) true else playerWhite
                } else if (placement != prevPlacement) {
                    when (movedColor(prevPlacement, placement)) {
                        'w' -> false
                        'b' -> true
                        else -> OverlayState.whiteToMove
                    }
                } else {
                    OverlayState.whiteToMove
                }
                lastPlacement = placement
                lastPlacementFlipped = flipped

                // Only play the player's color. When it is the opponent's turn, show no move.
                if (whiteToMove != playerWhite) {
                    mainHandler.post {
                        if (OverlayState.flipped != flipped) {
                            OverlayState.flipped = flipped
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("flipped", flipped).apply()
                        }
                        if (OverlayState.whiteToMove != whiteToMove) {
                            OverlayState.whiteToMove = whiteToMove
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("white", whiteToMove).apply()
                        }
                        OverlayState.highlightFrom = -1
                        OverlayState.highlightTo = -1
                        OverlayState.movePiece = ""
                        OverlayState.moveText = ""
                        refreshViews()
                        broadcastStatus("Status: opponent's turn. Waiting for your move.")
                    }
                    finishScan()
                    return@execute
                }

                val fen = BoardDetector.fenFromSquares(squares, flipped, whiteToMove)
                mainHandler.post {
                    if (OverlayState.flipped != flipped) {
                        OverlayState.flipped = flipped
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("flipped", flipped).apply()
                    }
                    if (OverlayState.whiteToMove != whiteToMove) {
                        OverlayState.whiteToMove = whiteToMove
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("white", whiteToMove).apply()
                    }
                    OverlayState.status = "FEN: $fen\nThinking..."
                    refreshViews()
                    broadcastStatus("Status: thinking...")
                }

                val best = engine.bestMove(fen, 12, 2000L)
                val from = if (best.length >= 4) squareFromName(best.substring(0, 2)) else -1
                val to = if (best.length >= 4) squareFromName(best.substring(2, 4)) else -1
                val sideLabel = if (whiteToMove) "White" else "Black"
                val text = if (from >= 0 && to >= 0) {
                    "FEN: $fen\nBest ($sideLabel): $best"
                } else {
                    "FEN: $fen\nNo move found"
                }
                val piece = if (from in 0..63 && from < placement.length) {
                    pieceSymbol(placement[from])
                } else ""
                val moveText = if (from >= 0 && to >= 0) {
                    "${squareName(from)}→${squareName(to)}"
                } else ""
                mainHandler.post {
                    if (from >= 0 && to >= 0) {
                        OverlayState.highlightFrom = from
                        OverlayState.highlightTo = to
                    } else {
                        OverlayState.highlightFrom = -1
                        OverlayState.highlightTo = -1
                    }
                    OverlayState.movePiece = piece
                    OverlayState.moveText = moveText
                    OverlayState.status = text
                    refreshViews()
                    broadcastStatus(text)
                }
                finishScan()
            } catch (e: Exception) {
                postStatus("Scan failed: " + (e.message ?: e.javaClass.simpleName))
                finishScan()
            }
        }
    }

    private fun finishScan() {
        mainHandler.post { scanning = false }
    }

    private fun squareName(idx: Int): String {
        val files = "abcdefgh"
        return "" + files[idx % 8] + (8 - idx / 8)
    }

    private fun pieceSymbol(c: Char): String = when (c) {
        'K' -> "♔"
        'Q' -> "♕"
        'R' -> "♖"
        'B' -> "♗"
        'N' -> "♘"
        'P' -> "♙"
        'k' -> "♚"
        'q' -> "♛"
        'r' -> "♜"
        'b' -> "♝"
        'n' -> "♞"
        'p' -> "♟"
        else -> ""
    }

    /** Which color moved between two placements: 'w', 'b', or null when it is unclear. */
    private fun movedColor(prev: String, cur: String): Char? {
        var wDiff = 0
        var bDiff = 0
        val n = minOf(prev.length, cur.length)
        for (i in 0 until n) {
            val a = prev[i]
            val b = cur[i]
            if (a == b) continue
            if (a.isUpperCase()) wDiff++ else if (a.isLowerCase()) bDiff++
            if (b.isUpperCase()) wDiff++ else if (b.isLowerCase()) bDiff++
        }
        if (wDiff == bDiff) return null
        return if (wDiff > bDiff) 'w' else 'b'
    }

    private fun postStatus(msg: String) {
        mainHandler.post {
            OverlayState.status = msg
            refreshViews()
            broadcastStatus("Status: $msg")
        }
    }

    private fun broadcastStatus(text: String) {
        val i = Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, text)
        sendBroadcast(i)
    }

    /** Stops the current capture session and removes its overlays. Safe to call more than once. */
    private fun releaseCapture() {
        session++
        autoOn = false
        scanning = false
        wantFreshFrame = false
        autoHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacksAndMessages(null)
        removeOverlays()
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (e: Exception) {
        }
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
        }
        try {
            projectionCallback?.let { projection?.unregisterCallback(it) }
            projection?.stop()
        } catch (e: Exception) {
        }
        projection = null
        virtualDisplay = null
        imageReader = null
        projectionCallback = null
        captureThread?.quitSafely()
        captureThread = null
        val old = latestFrame.getAndSet(null)
        if (old != null && !old.isRecycled) old.recycle()
        lastFrameTime = 0L
        frameTime.set(0L)
        lastPlacement = null
        OverlayState.highlightFrom = -1
        OverlayState.highlightTo = -1
        OverlayState.movePiece = ""
        OverlayState.moveText = ""
    }

    private fun removeOverlays() {
        val manager = wm ?: return
        try {
            highlightView?.let { manager.removeView(it) }
        } catch (e: Exception) {
        }
        try {
            bubbleView?.let { manager.removeView(it) }
        } catch (e: Exception) {
        }
        highlightView = null
        bubbleView = null
    }

    override fun onDestroy() {
        releaseCapture()
        worker.shutdownNow()
        broadcastStatus("Status: stopped")
        super.onDestroy()
    }
}
