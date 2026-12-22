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
import java.util.concurrent.atomic.AtomicReference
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
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val engine = UciEngine()
    // chess.com sprite matcher from the bundled assets; simple heuristic if assets are missing.
    private val classifier: PieceClassifier by lazy {
        ChessComClassifier.load(assets) ?: HeuristicClassifier()
    }
    private val latestFrame = AtomicReference<Bitmap?>(null)
    private var adjusting = false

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
            .setContentText("Tap the floating chess button to scan the board")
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
                val label = if (flipped) "Black at bottom" else "White at bottom"
                OverlayState.status = "Board: $label"
                arrowView?.invalidate()
                broadcastStatus("Status: Board: $label")
            }
            ACTION_SET_SIDE -> {
                val white = intent.getBooleanExtra(EXTRA_WHITE, true)
                OverlayState.whiteToMove = white
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("white", white).apply()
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
                val old = latestFrame.getAndSet(frame)
                if (old != null && !old.isRecycled) old.recycle()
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
        broadcastStatus("Status: running. Open the chess.com app, then tap ♟")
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
        OverlayState.status = if (OverlayState.whiteToMove) "White to move" else "Black to move"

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
                }
            },
            { delta ->
                val p = calibrateParams
                if (p != null) {
                    val ns = (p.width + delta).coerceIn(minFrame, maxFrame)
                    p.width = ns
                    p.height = ns
                    applyCalibration(p)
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
            "Frame locked. Touches go to the chess.com app."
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

    /**
     * Scan the screen. The overlays (arrow, frame, button) are hidden first, so the screen
     * capture of the chess.com app contains no overlay pixels. A fresh frame is taken about
     * half a second later.
     */
    fun captureAndAnalyze() {
        mainHandler.post {
            OverlayState.arrowFrom = -1
            OverlayState.arrowTo = -1
            arrowView?.visibility = View.INVISIBLE
            calibrateView?.visibility = View.INVISIBLE
            fabView?.visibility = View.INVISIBLE
            arrowView?.invalidate()
            mainHandler.postDelayed({ startScan() }, 550L)
        }
    }

    private fun startScan() {
        arrowView?.visibility = View.VISIBLE
        calibrateView?.visibility = View.VISIBLE
        fabView?.visibility = View.VISIBLE
        val current = latestFrame.get()
        val full = if (current != null && !current.isRecycled) {
            try {
                current.copy(Bitmap.Config.ARGB_8888, false)
            } catch (e: Exception) {
                null
            }
        } else null
        if (full == null) {
            OverlayState.status = "No screen frame yet"
            arrowView?.invalidate()
            return
        }
        OverlayState.status = "Scanning..."
        arrowView?.invalidate()
        worker.execute {
            try {
                val side = OverlayState.whiteToMove
                val flipped = OverlayState.flipped
                // Snap to the chess.com board when it is found; otherwise use the manual frame.
                val auto = ChessComBoardFinder.find(full)
                val frame = auto ?: RectF(OverlayState.frame)
                val fen = BoardDetector.detect(full, frame, side, flipped, classifier)
                full.recycle()
                mainHandler.post {
                    if (auto != null) moveFrameTo(auto)
                    OverlayState.status = "FEN: $fen\nThinking..."
                    arrowView?.invalidate()
                    broadcastStatus("FEN: $fen\nThinking...")
                }
                val best = engine.bestMove(fen, 12, 4000L)
                val from = if (best.length >= 4) squareFromName(best.substring(0, 2)) else -1
                val to = if (best.length >= 4) squareFromName(best.substring(2, 4)) else -1
                val text = "FEN: $fen\nBest: $best"
                mainHandler.post {
                    if (from >= 0 && to >= 0) {
                        OverlayState.arrowFrom = from
                        OverlayState.arrowTo = to
                    }
                    OverlayState.status = text
                    arrowView?.invalidate()
                    broadcastStatus(text)
                }
            } catch (e: Exception) {
                val msg = "Scan failed: " + (e.message ?: e.javaClass.simpleName)
                mainHandler.post {
                    OverlayState.status = msg
                    arrowView?.invalidate()
                    broadcastStatus(msg)
                }
            }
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
