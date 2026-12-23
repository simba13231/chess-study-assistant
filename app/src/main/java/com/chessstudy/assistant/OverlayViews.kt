package com.chessstudy.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/** Shared state between the service, the highlight view and the bubble. */
object OverlayState {
    val frame = RectF(0f, 0f, 0f, 0f)
    @Volatile var highlightFrom = -1
    @Volatile var highlightTo = -1
    @Volatile var status = ""
    @Volatile var whiteToMove = true
    @Volatile var flipped = false
    @Volatile var scanningOn = true
    @Volatile var movePiece = ""
    @Volatile var moveText = ""
}

/**
 * Full-screen, non-touchable view that highlights two board squares: the piece to move
 * and the square to move it to. No arrow, no frame, no text. Touches pass through.
 */
class HighlightView(context: Context) : View(context) {
    private val fromFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 255, 196, 0)
        style = Paint.Style.FILL
    }
    private val fromStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 196, 0)
        style = Paint.Style.STROKE
        strokeWidth = 7f
    }
    private val toFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 60, 200, 90)
        style = Paint.Style.FILL
    }
    private val toStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 40, 180, 70)
        style = Paint.Style.STROKE
        strokeWidth = 7f
    }

    private val loc = IntArray(2)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val f = OverlayState.frame
        if (f.width() <= 0f || f.height() <= 0f) return
        val from = OverlayState.highlightFrom
        val to = OverlayState.highlightTo
        // OverlayState.frame is in screen pixels. The window can start below the status
        // bar, so shift the canvas by the view's real position on the screen.
        getLocationOnScreen(loc)
        canvas.save()
        canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
        if (from in 0..63) drawSquare(canvas, f, from, fromFill, fromStroke)
        if (to in 0..63) drawSquare(canvas, f, to, toFill, toStroke)
        canvas.restore()
    }

    private fun drawSquare(canvas: Canvas, f: RectF, idx: Int, fill: Paint, stroke: Paint) {
        val flipped = OverlayState.flipped
        val row = idx / 8
        val col = idx % 8
        val sr = if (flipped) 7 - row else row
        val sc = if (flipped) 7 - col else col
        val cellW = f.width() / 8f
        val cellH = f.height() / 8f
        val left = f.left + sc * cellW
        val top = f.top + sr * cellH
        val r = RectF(left, top, left + cellW, top + cellH)
        val inset = 3f
        r.inset(inset, inset)
        canvas.drawRect(r, fill)
        canvas.drawRect(r, stroke)
    }
}

/**
 * Small draggable bubble. Shows only the piece and the move (for example "♖ d7→d8").
 * Drag = move the bubble anywhere. It has no scan button; scanning is turned on and off
 * with the switch in the app.
 */
class BubbleView(
    context: Context,
    private val onDrag: (Int, Int) -> Unit
) : View(context) {
    private val density = resources.displayMetrics.density
    private val bgOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(238, 24, 110, 210) }
    private val bgOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(228, 95, 95, 95) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val piecePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 26f * density
        setShadowLayer(3f, 0f, 2f, Color.BLACK)
    }
    private val movePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        textSize = 11f * density
    }
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var moved = false
    private val slop = 10f * density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 1.5f * density
        val on = OverlayState.scanningOn
        canvas.drawCircle(cx, cy, r, if (on) bgOn else bgOff)
        canvas.drawCircle(cx, cy, r, ring)
        val piece = OverlayState.movePiece
        if (piece.isNotEmpty()) {
            canvas.drawText(piece, cx, cy + 3f * density, piecePaint)
        }
        val move = OverlayState.moveText
        val label = when {
            !on -> "off"
            move.isNotEmpty() -> move
            else -> "..."
        }
        canvas.drawText(label, cx, cy + 21f * density, movePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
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
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }
}
