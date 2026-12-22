package com.chessstudy.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Shared state between the service, the arrow view and the calibration frame. */
object OverlayState {
    val frame = RectF(0f, 0f, 0f, 0f)
    @Volatile var arrowFrom = -1
    @Volatile var arrowTo = -1
    @Volatile var status = ""
    @Volatile var whiteToMove = true
    @Volatile var flipped = false
    @Volatile var adjusting = false
}

/** Full-screen, non-touchable view that draws the calibration frame, arrow and status text. */
class ArrowView(context: Context) : View(context) {
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 0, 210, 255)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 200, 0)
        style = Paint.Style.STROKE
        strokeWidth = 12f
        strokeCap = Paint.Cap.ROUND
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 200, 0)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        setShadowLayer(4f, 0f, 2f, Color.BLACK)
    }
    private val textBgPaint = Paint().apply { color = Color.argb(170, 0, 0, 0) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val f = OverlayState.frame
        if (f.width() > 0f && f.height() > 0f) {
            canvas.drawRect(f, framePaint)
            val hs = 26f
            canvas.drawLine(f.right - hs, f.bottom, f.right, f.bottom, framePaint)
            canvas.drawLine(f.right, f.bottom - hs, f.right, f.bottom, framePaint)
        }
        val from = OverlayState.arrowFrom
        val to = OverlayState.arrowTo
        if (from in 0..63 && to in 0..63 && f.width() > 0f) {
            val flipped = OverlayState.flipped
            val fromRow = if (flipped) 7 - from / 8 else from / 8
            val fromFile = if (flipped) 7 - from % 8 else from % 8
            val toRow = if (flipped) 7 - to / 8 else to / 8
            val toFile = if (flipped) 7 - to % 8 else to % 8
            val x1 = f.left + (fromFile + 0.5f) * f.width() / 8f
            val y1 = f.top + (fromRow + 0.5f) * f.height() / 8f
            val x2 = f.left + (toFile + 0.5f) * f.width() / 8f
            val y2 = f.top + (toRow + 0.5f) * f.height() / 8f
            val dx = x2 - x1
            val dy = y2 - y1
            val len = hypot(dx, dy)
            if (len > 1f) {
                val sx = x1 + dx / len * (f.width() / 16f)
                val sy = y1 + dy / len * (f.height() / 16f)
                val ex = x2 - dx / len * (f.width() / 22f)
                val ey = y2 - dy / len * (f.height() / 22f)
                canvas.drawLine(sx, sy, ex, ey, arrowPaint)
                val angle = Math.atan2(dy.toDouble(), dx.toDouble())
                val headLen = f.width() / 9f
                val p1x = ex - headLen * Math.cos(angle - Math.PI / 7).toFloat()
                val p1y = ey - headLen * Math.sin(angle - Math.PI / 7).toFloat()
                val p2x = ex - headLen * Math.cos(angle + Math.PI / 7).toFloat()
                val p2y = ey - headLen * Math.sin(angle + Math.PI / 7).toFloat()
                val path = Path()
                path.moveTo(ex, ey)
                path.lineTo(p1x, p1y)
                path.lineTo(p2x, p2y)
                path.close()
                canvas.drawPath(path, headPaint)
            }
        }
        val status = OverlayState.status
        if (status.isNotEmpty()) {
            val lines = status.split("\n")
            val lineH = 42f
            val top = 40f
            var maxW = 0f
            for (line in lines) maxW = max(maxW, textPaint.measureText(line))
            canvas.drawRect(12f, top, 28f + maxW, top + lines.size * lineH + 16f, textBgPaint)
            var y = top + 34f
            for (line in lines) {
                canvas.drawText(line, 20f, y, textPaint)
                y += lineH
            }
        }
    }
}

/**
 * Touchable window that sits exactly on the calibration frame.
 * Drag inside to move it; drag the bottom-right corner to resize (square kept).
 */
class CalibrateView(
    context: Context,
    private val onMove: (Int, Int) -> Unit,
    private val onResize: (Int) -> Unit,
    private val onRelease: () -> Unit
) : View(context) {
    private var mode = 0
    private var lastRawX = 0f
    private var lastRawY = 0f
    private val corner = 70f
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 0, 210, 255)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 0, 210, 255)
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(1f, 1f, width - 1f, height - 1f, borderPaint)
        // Resize handle in the bottom-right corner.
        canvas.drawRect(width - corner * 0.5f, height - corner * 0.5f, width - 5f, height - 5f, handlePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = event.rawX
                lastRawY = event.rawY
                mode = if (event.x >= width - corner && event.y >= height - corner) 2 else 1
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - lastRawX).toInt()
                val dy = (event.rawY - lastRawY).toInt()
                lastRawX = event.rawX
                lastRawY = event.rawY
                if (mode == 1 && (dx != 0 || dy != 0)) onMove(dx, dy)
                if (mode == 2 && (dx != 0 || dy != 0)) onResize(max(dx, dy))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mode = 0
                onRelease()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

/** Small draggable floating button. Tap = capture, long press = lock/unlock frame, drag = move. */
class FloatingButtonView(
    context: Context,
    private val onTap: () -> Unit,
    private val onDrag: (Int, Int) -> Unit,
    private val onLongPress: () -> Unit = {}
) : View(context) {
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 30, 120, 220) }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 44f
        textAlign = Paint.Align.CENTER
    }
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var downTime = 0L
    private var moved = false
    private val slop = 16f
    private val longPressMs = 550L

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = min(width, height) / 2f - 2f
        canvas.drawCircle(width / 2f, height / 2f, r, bg)
        canvas.drawText("♟", width / 2f, height / 2f + 16f, txt)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                downTime = event.eventTime
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - lastRawX
                val dy = event.rawY - lastRawY
                if (hypot(event.rawX - downRawX, event.rawY - downRawY) > slop) moved = true
                if (moved) onDrag(dx.toInt(), dy.toInt())
                lastRawX = event.rawX
                lastRawY = event.rawY
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    if (event.eventTime - downTime >= longPressMs) onLongPress() else onTap()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
