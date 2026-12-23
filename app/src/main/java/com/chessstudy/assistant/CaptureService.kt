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
import kotlin.math.abs
import kotlin.math.max

class CaptureService : Service() {

    companion object {
        const val ACTION_START = "com.chessstudy.assistant.START"
        const val ACTION_STOP = "com.chessstudy.assistant.STOP"
        const val ACTION_SET_SIDE = "com.chessstudy.assistant.SET_SIDE"
        const val ACTION_SCAN = "com.chessstudy.assistant.SCAN"
        const val ACTION_TOGGLE_ADJUST = "com.chessstudy.assistant.TOGGLE_ADJUST"
        const val ACTION_SET_FLIP = "com.chessstudy.assistant.SET_FLIP"
        const val ACTION_STATUS = "com.chessstudy.assistant.STATUS"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_WHITE = "white"
        const val EXTRA_FLIP = "flip"
        const val EXTRA_STATUS = "status"
        private const val CHANNEL_ID = "chess_assistant"
        private const val NOTIF_ID = 4242
        private const val PREFS = "chess_assistant_prefs"

        /** How often the auto loop looks at the screen for a change. */
        private const val AUTO_TICK_MS = 900L

        /** Cells (of 16x16) that must change before the board counts as changed. */
        private const val CHANGE_CELLS = 3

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
    private var adjusting = false

    // Auto mode state.
    @Volatile private var autoOn = false
    @Volatile private var scanning = false
    private var referenceSig: IntArray? = null
    private var pendingSig: IntArray? = null
    private var lastPlacement: String? = null
    private var lastPlacementFlipped = false

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var projectionCallback: MediaProjection.Callback? = null

    private var wm: WindowManager? = null
    private var arrowView: ArrowView? = null
    private var calibrateView: CalibrateView? = null
    private var fabView: FloatingButtonView? = null
    private var arrowParams: WindowManager.LayoutParams? = null
    private var calibrateParams: WindowManager.LayoutParams? = null
    private var fabParams: WindowManager.LayoutParams? = null

    private var screenW = 1080
    private var screenH = 1920
    private var frameSize = 700
    private var frameX = 100
    private var frameY = 300
    private var lastFrameTime = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        OverlayState.whiteToMove = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("white", true)
        OverlayState.flipped = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("flipped", false)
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
            .setContentText("Auto scan is on. It finds the board and shows the best move.")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SCAN -> {
                captureAndAnalyze()
            }
            ACTION_TOGGLE_ADJUST -> {
                setAdjusting(!adjusting)
            }
            ACTION_SET_FLIP -> {
                val flipped = intent.getBooleanExtra(EXTRA_FLIP, false)
                OverlayState.flipped = flipped
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("flipped", flipped).apply()
                // A manual change starts a new move-history track.
                lastPlacement = null
                refreshReference(0L)
                val label = if (flipped) "Black at bottom" else "White at bottom"
                OverlayState.status = "Board: $label"
                arrowView?.invalidate()
                broadcastStatus("Status: Board: $label")
            }
            ACTION_SET_SIDE -> {
                val white = intent.getBooleanExtra(EXTRA_WHITE, true)
                OverlayState.whiteToMove = white
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("white", white).apply()
                refreshReference(0L)
                val label = if (white) "White to move" else "Black to move"
                OverlayState.status = label
                arrowView?.invalidate()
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
                startCapture(resultCode, data)
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        if (projection != null) return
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
                val now = System.currentTimeMillis()
                if (now - lastFrameTime < 400) return@setOnImageAvailableListener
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
        autoHandler.postDelayed(autoTick, 800L)
        broadcastStatus("Status: auto scan on. Open a chess.com game.")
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
        if (arrowView != null) return
        val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager
        frameSize = (minOf(screenW, screenH) * 0.72f).toInt()
        frameX = (screenW - frameSize) / 2
        frameY = (screenH - frameSize) / 2
        OverlayState.frame.set(
            frameX.toFloat(), frameY.toFloat(),
            (frameX + frameSize).toFloat(), (frameY + frameSize).toFloat()
        )
        OverlayState.arrowFrom = -1
        OverlayState.arrowTo = -1
        OverlayState.status = "Auto scan on. Waiting for the board..."

        val av = ArrowView(this)
        val ap = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        ap.gravity = Gravity.TOP or Gravity.START
        ap.x = 0
        ap.y = 0
        manager.addView(av, ap)
        arrowView = av
        arrowParams = ap

        val minFrame = (minOf(screenW, screenH) * 0.2f).toInt()
        val maxFrame = minOf(screenW, screenH)
        val cv = CalibrateView(
            this,
            { dx, dy ->
                val p = calibrateParams
                if (p != null) {
                    p.x += dx
                    p.y += dy
                    applyCalibration(p)
                    refreshReference(0L)
                }
            },
            { delta ->
                val p = calibrateParams
                if (p != null) {
                    val ns = (p.width + delta).coerceIn(minFrame, maxFrame)
                    p.width = ns
                    p.height = ns
                    applyCalibration(p)
                    refreshReference(0L)
                }
            },
            { }
        )
        // The frame is touch-through by default, so touches reach the chess.com app.
        // It becomes touchable only while "adjust frame" mode is on.
        val cp = WindowManager.LayoutParams(
            frameSize, frameSize, frameX, frameY,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        cp.gravity = Gravity.TOP or Gravity.START
        manager.addView(cv, cp)
        calibrateView = cv
        calibrateParams = cp
        adjusting = false
        OverlayState.adjusting = false

        val fab = FloatingButtonView(
            this,
            { captureAndAnalyze() },
            { dx, dy -> moveFab(dx, dy) },
            { setAdjusting(!adjusting) }
        )
        val fp = WindowManager.LayoutParams(
            fabSize(), fabSize(), 24, 300,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        fp.gravity = Gravity.TOP or Gravity.START
        manager.addView(fab, fp)
        fabView = fab
        fabParams = fp
    }

    /** On: the cyan frame takes touches so it can be dragged/resized. Off: touches pass through. */
    private fun setAdjusting(on: Boolean) {
        adjusting = on
        OverlayState.adjusting = on
        val p = calibrateParams ?: return
        if (on) {
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try {
            calibrateView?.let { wm?.updateViewLayout(it, p) }
        } catch (e: Exception) {
            // Window may already be removed.
        }
        val msg = if (on) {
            "Frame unlocked. Drag the frame or its bottom-right corner. Long-press ♟ to lock it."
        } else {
            "Frame locked. Auto scan is running."
        }
        OverlayState.status = msg
        arrowView?.invalidate()
        broadcastStatus("Status: $msg")
    }

    /** Snap the calibration frame and the arrow area to the found board. */
    private fun moveFrameTo(rect: RectF) {
        val p = calibrateParams ?: return
        p.x = rect.left.toInt()
        p.y = rect.top.toInt()
        p.width = rect.width().toInt()
        p.height = rect.height().toInt()
        applyCalibration(p)
    }

    private fun fabSize(): Int = 130

    private fun applyCalibration(cp: WindowManager.LayoutParams) {
        val cv = calibrateView ?: return
        val manager = wm ?: return
        cp.width = cp.width.coerceAtMost(minOf(screenW, screenH))
        cp.height = cp.width
        cp.x = cp.x.coerceIn(0, max(0, screenW - cp.width))
        cp.y = cp.y.coerceIn(0, max(0, screenH - cp.height))
        try {
            manager.updateViewLayout(cv, cp)
        } catch (e: Exception) {
            // Window may already be removed.
        }
        OverlayState.frame.set(
            cp.x.toFloat(), cp.y.toFloat(),
            (cp.x + cp.width).toFloat(), (cp.y + cp.height).toFloat()
        )
        arrowView?.invalidate()
    }

    private fun moveFab(dx: Int, dy: Int) {
        val fp = fabParams ?: return
        val manager = wm ?: return
        fp.x = (fp.x + dx).coerceIn(0, max(0, screenW - fp.width))
        fp.y = (fp.y + dy).coerceIn(0, max(0, screenH - fp.height))
        try {
            fabView?.let { manager.updateViewLayout(it, fp) }
        } catch (e: Exception) {
            // Ignore.
        }
    }

    // ---------------------------------------------------------------- auto loop

    private val autoTick = object : Runnable {
        override fun run() {
            if (!autoOn) return
            try {
                autoPoll()
            } catch (e: Exception) {
                // Ignore a bad frame and try again on the next tick.
            }
            autoHandler.postDelayed(this, AUTO_TICK_MS)
        }
    }

    /**
     * Cheap check without hiding the overlays: compare a 16x16 brightness grid of the board
     * area with the last clean reading. The arrow and frame are static, so a real board change
     * (a move, a new puzzle, a new screen) stands out. A scan starts only after the board
     * looks stable on two ticks in a row.
     */
    private fun autoPoll() {
        if (scanning) return
        val frame = latestFrame.get() ?: return
        if (frame.isRecycled) return
        val rect = RectF(OverlayState.frame)
        if (rect.width() < 80f || rect.height() < 80f) return
        val sig = signature(frame, rect)
        val ref = referenceSig
        val changed = ref == null || cellsDiffer(sig, ref) >= CHANGE_CELLS
        if (changed) {
            val pending = pendingSig
            if (pending != null && cellsDiffer(sig, pending) <= 1) {
                pendingSig = null
                captureAndAnalyze()
            } else {
                pendingSig = sig
            }
        } else {
            pendingSig = null
        }
    }

    /** 16x16 grid of average brightness over the board area (0..255 per cell). */
    private fun signature(frame: Bitmap, rect: RectF): IntArray {
        val grid = 16
        val out = IntArray(grid * grid)
        val w = frame.width
        val h = frame.height
        val cw = rect.width() / grid
        val ch = rect.height() / grid
        val shifts = floatArrayOf(-0.18f, 0.18f)
        for (gy in 0 until grid) {
            val cy = rect.top + (gy + 0.5f) * ch
            for (gx in 0 until grid) {
                val cx = rect.left + (gx + 0.5f) * cw
                var sum = 0
                var cnt = 0
                for (sy in shifts) {
                    val y = (cy + sy * ch).toInt()
                    if (y !in 0 until h) continue
                    for (sx in shifts) {
                        val x = (cx + sx * cw).toInt()
                        if (x !in 0 until w) continue
                        val c = frame.getPixel(x, y)
                        val r = (c shr 16) and 0xFF
                        val g = (c shr 8) and 0xFF
                        val b = c and 0xFF
                        sum += (r * 77 + g * 150 + b * 29) shr 8
                        cnt++
                    }
                }
                out[gy * grid + gx] = if (cnt > 0) sum / cnt else 0
            }
        }
        return out
    }

    private fun cellsDiffer(a: IntArray, b: IntArray): Int {
        var changed = 0
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            if (abs(a[i] - b[i]) > 22) changed++
        }
        return changed
    }

    /**
     * Store a fresh reference signature from the current (overlaid) screen and end the scan.
     * Call this after the arrow and frame are drawn again.
     */
    private fun refreshReference(delayMs: Long) {
        mainHandler.postDelayed({
            val frame = latestFrame.get()
            val rect = RectF(OverlayState.frame)
            if (frame != null && !frame.isRecycled && rect.width() >= 80f && rect.height() >= 80f) {
                try {
                    referenceSig = signature(frame, rect)
                } catch (e: Exception) {
                    referenceSig = null
                }
            }
            pendingSig = null
            scanning = false
        }, delayMs)
    }

    // ---------------------------------------------------------------- scan

    /**
     * Scan the screen now. The overlays (arrow, frame, button) are hidden first, so the
     * screen capture of the chess.com app contains no overlay pixels. A fresh frame is
     * taken about half a second later.
     */
    fun captureAndAnalyze() {
        if (scanning) return
        scanning = true
        mainHandler.post {
            OverlayState.arrowFrom = -1
            OverlayState.arrowTo = -1
            arrowView?.visibility = View.INVISIBLE
            calibrateView?.visibility = View.INVISIBLE
            fabView?.visibility = View.INVISIBLE
            OverlayState.status = "Scanning..."
            arrowView?.invalidate()
        }
        val hideAt = System.currentTimeMillis()
        mainHandler.postDelayed({ grabCleanFrame(hideAt, 0) }, 550L)
    }

    private fun showOverlays() {
        arrowView?.visibility = View.VISIBLE
        calibrateView?.visibility = View.VISIBLE
        fabView?.visibility = View.VISIBLE
    }

    private fun grabCleanFrame(hideAt: Long, attempt: Int) {
        if (!frameTime.get().let { it >= hideAt + HIDE_SETTLE_MS }) {
            if (attempt < 5) {
                mainHandler.postDelayed({ grabCleanFrame(hideAt, attempt + 1) }, 180L)
                return
            }
        }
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
            mainHandler.post {
                OverlayState.status = "No screen frame yet"
                arrowView?.invalidate()
                broadcastStatus("Status: No screen frame yet")
            }
            refreshReference(0L)
            return
        }
        analyze(full)
    }

    private fun analyze(full: Bitmap) {
        worker.execute {
            try {
                val auto = ChessComBoardFinder.find(full)
                val frame = auto ?: RectF(OverlayState.frame)
                if (frame.width() < 80f || frame.height() < 80f) {
                    full.recycle()
                    postStatus("No board found. Open a chess.com game.")
                    refreshReference(200L)
                    return@execute
                }
                val squares = BoardDetector.readSquares(full, frame, classifier)
                full.recycle()
                if (!BoardDetector.isPlausible(squares)) {
                    mainHandler.post { if (auto != null) moveFrameTo(auto) }
                    postStatus("No chess position on screen yet.")
                    refreshReference(200L)
                    return@execute
                }

                // Auto calibration: pick the board side where the pieces stand on home ranks.
                val flipped = BoardDetector.autoFlipped(squares, OverlayState.flipped)
                val placement = BoardDetector.placement(squares, flipped)

                // Auto side to move: compare with the last position and see whose piece moved.
                var whiteToMove = OverlayState.whiteToMove
                val prevPlacement = lastPlacement
                if (prevPlacement != null && lastPlacementFlipped == flipped && placement != prevPlacement) {
                    val moved = movedColor(prevPlacement, placement)
                    if (moved == 'w') whiteToMove = false
                    else if (moved == 'b') whiteToMove = true
                }
                lastPlacement = placement
                lastPlacementFlipped = flipped

                val fen = BoardDetector.fenFromSquares(squares, flipped, whiteToMove)
                mainHandler.post {
                    if (auto != null) moveFrameTo(auto)
                    if (OverlayState.flipped != flipped) {
                        OverlayState.flipped = flipped
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("flipped", flipped).apply()
                    }
                    if (OverlayState.whiteToMove != whiteToMove) {
                        OverlayState.whiteToMove = whiteToMove
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("white", whiteToMove).apply()
                    }
                    val msg = "FEN: $fen\nThinking..."
                    OverlayState.status = msg
                    arrowView?.invalidate()
                    broadcastStatus(msg)
                }

                val best = engine.bestMove(fen, 12, 4000L)
                val from = if (best.length >= 4) squareFromName(best.substring(0, 2)) else -1
                val to = if (best.length >= 4) squareFromName(best.substring(2, 4)) else -1
                val sideLabel = if (whiteToMove) "White" else "Black"
                val text = if (from >= 0 && to >= 0) {
                    "FEN: $fen\nBest ($sideLabel): $best"
                } else {
                    "FEN: $fen\nNo move found"
                }
                mainHandler.post {
                    if (from >= 0 && to >= 0) {
                        OverlayState.arrowFrom = from
                        OverlayState.arrowTo = to
                    } else {
                        OverlayState.arrowFrom = -1
                        OverlayState.arrowTo = -1
                    }
                    OverlayState.status = text
                    arrowView?.invalidate()
                    broadcastStatus(text)
                }
                // Wait a moment so the arrow is on screen, then take the new reference.
                refreshReference(350L)
            } catch (e: Exception) {
                postStatus("Scan failed: " + (e.message ?: e.javaClass.simpleName))
                refreshReference(200L)
            }
        }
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
            arrowView?.invalidate()
            broadcastStatus("Status: $msg")
        }
    }

    private fun broadcastStatus(text: String) {
        val i = Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, text)
        sendBroadcast(i)
    }

    private fun removeOverlays() {
        val manager = wm ?: return
        try {
            arrowView?.let { manager.removeView(it) }
        } catch (e: Exception) {
        }
        try {
            calibrateView?.let { manager.removeView(it) }
        } catch (e: Exception) {
        }
        try {
            fabView?.let { manager.removeView(it) }
        } catch (e: Exception) {
        }
        arrowView = null
        calibrateView = null
        fabView = null
    }

    override fun onDestroy() {
        autoOn = false
        autoHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacksAndMessages(null)
        removeOverlays()
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
        }
        try {
            imageReader?.close()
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
        worker.shutdownNow()
        broadcastStatus("Status: stopped")
        super.onDestroy()
    }
}
