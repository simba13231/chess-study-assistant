package com.chessstudy.assistant.board

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.sqrt

/** A detected chess piece. type is one of p n b r q k; white is true for white pieces. */
data class Piece(val type: Char, val white: Boolean)

/**
 * Interface for the square classifier.
 * Replace HeuristicClassifier with an ONNX Runtime or LiteRT implementation that
 * loads a bundled .onnx / .tflite model from assets. Nothing is downloaded at runtime.
 */
interface PieceClassifier {
    fun classify(square: Bitmap): Piece?
}

/**
 * Offline heuristic placeholder. It looks for contrast between the center of a square
 * and its border to guess if a piece is present and which color it is.
 * It is not a trained model; swap in a real classifier for accurate FEN detection.
 */
class HeuristicClassifier : PieceClassifier {
    override fun classify(square: Bitmap): Piece? {
        val w = square.width
        val h = square.height
        if (w < 8 || h < 8) return null
        var centerSum = 0.0
        var centerCount = 0
        var ringSum = 0.0
        var ringCount = 0
        val x0 = (w * 0.3).toInt()
        val x1 = (w * 0.7).toInt()
        val y0 = (h * 0.3).toInt()
        val y1 = (h * 0.7).toInt()
        val inset = (w * 0.08).toInt().coerceAtLeast(1)
        for (y in 0 until h step 2) {
            for (x in 0 until w step 2) {
                val c = square.getPixel(x, y)
                val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                if (x in x0 until x1 && y in y0 until y1) {
                    centerSum += lum
                    centerCount++
                } else if (x < inset || x >= w - inset || y < inset || y >= h - inset) {
                    ringSum += lum
                    ringCount++
                }
            }
        }
        if (centerCount == 0 || ringCount == 0) return null
        val centerAvg = centerSum / centerCount
        val ringAvg = ringSum / ringCount
        val diff = abs(centerAvg - ringAvg)
        if (diff < 18.0) return null
        val white = centerAvg > ringAvg
        return Piece('p', white)
    }
}

object BoardDetector {
    /** Crop the board area from the full screenshot using the calibration frame (screen pixels). */
    fun cropBoard(full: Bitmap, frame: RectF): Bitmap {
        val left = frame.left.toInt().coerceIn(0, full.width - 1)
        val top = frame.top.toInt().coerceIn(0, full.height - 1)
        val right = frame.right.toInt().coerceIn(left + 1, full.width)
        val bottom = frame.bottom.toInt().coerceIn(top + 1, full.height)
        return Bitmap.createBitmap(full, left, top, right - left, bottom - top)
    }

    /**
     * Split the calibrated board into 64 squares and build a FEN string.
     * flipped = true means the board is seen from Black's side (Black at the bottom).
     */
    fun detect(
        full: Bitmap,
        frame: RectF,
        whiteToMove: Boolean,
        flipped: Boolean,
        classifier: PieceClassifier
    ): String {
        val board = cropBoard(full, frame)
        val cellW = board.width / 8.0
        val cellH = board.height / 8.0
        val squares = arrayOfNulls<Piece>(64) // index 0 = a8, 63 = h1
        for (sr in 0 until 8) {
            for (sc in 0 until 8) {
                val engineSq = if (!flipped) sr * 8 + sc else (7 - sr) * 8 + (7 - sc)
                val x0 = (sc * cellW).toInt().coerceIn(0, board.width - 1)
                val y0 = (sr * cellH).toInt().coerceIn(0, board.height - 1)
                val x1 = ((sc + 1) * cellW).toInt().coerceIn(x0 + 1, board.width)
                val y1 = ((sr + 1) * cellH).toInt().coerceIn(y0 + 1, board.height)
                val cell = Bitmap.createBitmap(board, x0, y0, x1 - x0, y1 - y0)
                squares[engineSq] = classifier.classify(cell)
                cell.recycle()
            }
        }
        if (board != full && !board.isRecycled) board.recycle()
        val sb = StringBuilder()
        for (row in 0 until 8) {
            var empty = 0
            for (col in 0 until 8) {
                val p = squares[row * 8 + col]
                if (p == null) {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    val ch = p.type.lowercaseChar()
                    sb.append(if (p.white) ch.uppercaseChar() else ch)
                }
            }
            if (empty > 0) sb.append(empty)
            if (row < 7) sb.append('/')
        }
        val side = if (whiteToMove) "w" else "b"
        return sb.toString() + " " + side + " - - 0 1"
    }
}
