package com.chessstudy.assistant.board

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs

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
     * Classify all 64 screen cells once. Index = sr * 8 + sc.
     * sr = 0 is the top row on the screen, sc = 0 is the left column on the screen.
     */
    fun readSquares(full: Bitmap, frame: RectF, classifier: PieceClassifier): Array<Piece?> {
        val board = cropBoard(full, frame)
        val cellW = board.width / 8.0
        val cellH = board.height / 8.0
        val squares = arrayOfNulls<Piece>(64)
        for (sr in 0 until 8) {
            for (sc in 0 until 8) {
                val x0 = (sc * cellW).toInt().coerceIn(0, board.width - 1)
                val y0 = (sr * cellH).toInt().coerceIn(0, board.height - 1)
                val x1 = ((sc + 1) * cellW).toInt().coerceIn(x0 + 1, board.width)
                val y1 = ((sr + 1) * cellH).toInt().coerceIn(y0 + 1, board.height)
                val cell = Bitmap.createBitmap(board, x0, y0, x1 - x0, y1 - y0)
                squares[sr * 8 + sc] = classifier.classify(cell)
                cell.recycle()
            }
        }
        if (board != full && !board.isRecycled) board.recycle()
        return squares
    }

    /**
     * Build a FEN from the screen cells. Engine index 0 = a8.
     * flipped = true means the board is seen from Black's side (Black at the bottom).
     */
    fun fenFromSquares(squares: Array<Piece?>, flipped: Boolean, whiteToMove: Boolean): String {
        val sb = StringBuilder()
        for (er in 0 until 8) {
            var empty = 0
            for (ec in 0 until 8) {
                val sr = if (flipped) 7 - er else er
                val sc = if (flipped) 7 - ec else ec
                val p = squares[sr * 8 + sc]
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
            if (er < 7) sb.append('/')
        }
        val side = if (whiteToMove) "w" else "b"
        return sb.toString() + " " + side + " - - 0 1"
    }

    /** Split the calibrated board into 64 squares and build a FEN string. */
    fun detect(
        full: Bitmap,
        frame: RectF,
        whiteToMove: Boolean,
        flipped: Boolean,
        classifier: PieceClassifier
    ): String {
        val squares = readSquares(full, frame, classifier)
        return fenFromSquares(squares, flipped, whiteToMove)
    }

    /**
     * Placement string in engine order (index 0 = a8), one char per square, '.' for empty.
     * Upper case = white piece, lower case = black piece. Used to see whose piece moved.
     */
    fun placement(squares: Array<Piece?>, flipped: Boolean): String {
        val sb = StringBuilder(64)
        for (er in 0 until 8) {
            for (ec in 0 until 8) {
                val sr = if (flipped) 7 - er else er
                val sc = if (flipped) 7 - ec else ec
                val p = squares[sr * 8 + sc]
                sb.append(
                    when {
                        p == null -> '.'
                        p.white -> p.type.uppercaseChar()
                        else -> p.type
                    }
                )
            }
        }
        return sb.toString()
    }

    /** Basic chess sanity check: one king per side, sane piece counts. */
    fun isPlausible(squares: Array<Piece?>): Boolean {
        var wk = 0
        var bk = 0
        var total = 0
        var wp = 0
        var bp = 0
        for (p in squares) {
            if (p == null) continue
            total++
            if (p.type == 'k') {
                if (p.white) wk++ else bk++
            }
            if (p.type == 'p') {
                if (p.white) wp++ else bp++
            }
        }
        return wk == 1 && bk == 1 && total in 2..32 && wp <= 8 && bp <= 8
    }

    /**
     * Auto calibration of the board side. Tries both orientations and keeps the one where
     * the pieces stand on their home ranks (white on the bottom, black on the top).
     * Returns current if both look equally good.
     */
    fun autoFlipped(squares: Array<Piece?>, current: Boolean): Boolean {
        fun score(flipped: Boolean): Int {
            var s = 0
            for (sr in 0 until 8) {
                for (sc in 0 until 8) {
                    val p = squares[sr * 8 + sc] ?: continue
                    val er = if (flipped) 7 - sr else sr
                    val back = if (p.white) 7 else 0
                    val homePawn = if (p.white) 6 else 1
                    val enemyPawn = if (p.white) 1 else 6
                    when (p.type) {
                        'p' -> {
                            if (er == homePawn) s += 3
                            else if (er == enemyPawn) s -= 4
                        }
                        'k' -> {
                            if (er == back) s += 2
                            else if (er == 7 - back) s -= 3
                        }
                        else -> {
                            if (er == back) s += 1
                        }
                    }
                }
            }
            return s
        }
        val notFlipped = score(false)
        val flipped = score(true)
        return when {
            notFlipped > flipped -> false
            flipped > notFlipped -> true
            else -> current
        }
    }
}
