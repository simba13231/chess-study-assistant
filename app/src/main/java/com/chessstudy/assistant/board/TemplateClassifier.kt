package com.chessstudy.assistant.board

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * Offline piece classifier tuned for the chess.com mobile app.
 *
 * The APK ships chess.com piece sprites (assets/pieces): neo, classic, wood and glass sets.
 * For each board square the classifier builds the expected picture (sprite over the square's
 * own background color), tries small offsets to absorb grid misalignment, and keeps the sprite
 * with the lowest error. A square that already looks like plain background is empty.
 * Nothing is downloaded at runtime.
 */
class ChessComClassifier private constructor(private val templates: List<Template>) : PieceClassifier {

    private class Template(val piece: Piece, val pc: FloatArray, val alpha: FloatArray)

    private val coarse = FloatArray(templates.size)

    companion object {
        /** Size the square and the sprites are compared at. */
        private const val N = 32

        /** Max grid offset tried, in N-pixels (about 6 screen pixels on a 1080 wide screen). */
        private const val SHIFT = 2
        private const val TOP_K = 8

        /** Below this, a square is plain background (no piece). */
        private const val EMPTY_ERR = 55f

        /** A piece must explain the square clearly better than plain background. */
        private const val MAX_RATIO = 0.80f

        private val SETS = arrayOf("neo", "classic", "wood", "glass")
        private val PIECES = arrayOf(
            "wk", "wq", "wr", "wb", "wn", "wp",
            "bk", "bq", "br", "bb", "bn", "bp"
        )

        /** Loads the bundled sprites. Returns null if the assets are missing or broken. */
        fun load(assets: AssetManager): ChessComClassifier? {
            val list = ArrayList<Template>()
            for (set in SETS) {
                for (code in PIECES) {
                    val bmp = try {
                        assets.open("pieces/${set}_$code.png").use { BitmapFactory.decodeStream(it) }
                    } catch (e: Exception) {
                        null
                    } ?: continue
                    val t = makeTemplate(bmp, code)
                    bmp.recycle()
                    if (t != null) list.add(t)
                }
            }
            return if (list.size >= PIECES.size) ChessComClassifier(list) else null
        }

        private fun makeTemplate(src: Bitmap, code: String): Template? {
            val scaled = if (src.width == N && src.height == N) src else Bitmap.createScaledBitmap(src, N, N, true)
            val px = IntArray(N * N)
            scaled.getPixels(px, 0, N, 0, 0, N, N)
            if (scaled !== src) scaled.recycle()
            val pc = FloatArray(N * N * 3)
            val alpha = FloatArray(N * N)
            for (i in 0 until N * N) {
                val c = px[i]
                pc[i * 3] = ((c shr 16) and 0xFF).toFloat()
                pc[i * 3 + 1] = ((c shr 8) and 0xFF).toFloat()
                pc[i * 3 + 2] = (c and 0xFF).toFloat()
                alpha[i] = ((c ushr 24) and 0xFF) / 255f
            }
            return Template(Piece(code[1], code[0] == 'w'), pc, alpha)
        }
    }

    override fun classify(square: Bitmap): Piece? {
        if (templates.isEmpty() || square.width < 8 || square.height < 8) return null
        val small = if (square.width == N && square.height == N) square
        else Bitmap.createScaledBitmap(square, N, N, true)
        val px = IntArray(N * N)
        small.getPixels(px, 0, N, 0, 0, N, N)
        if (small !== square) small.recycle()

        val pr = FloatArray(N * N)
        val pg = FloatArray(N * N)
        val pb = FloatArray(N * N)
        for (i in 0 until N * N) {
            val c = px[i]
            pr[i] = ((c shr 16) and 0xFF).toFloat()
            pg[i] = ((c shr 8) and 0xFF).toFloat()
            pb[i] = (c and 0xFF).toFloat()
        }

        // Square background = per-channel median of the four corner patches.
        // chess.com pieces do not reach the corners, so this also works on highlighted squares.
        val k = N / 8
        val cnt = 4 * k * k
        val sr = FloatArray(cnt)
        val sg = FloatArray(cnt)
        val sb = FloatArray(cnt)
        var n = 0
        for (cy in 0 until 2) {
            val oy = if (cy == 0) 0 else N - k
            for (cx in 0 until 2) {
                val ox = if (cx == 0) 0 else N - k
                for (y in oy until oy + k) {
                    val row = y * N
                    for (x in ox until ox + k) {
                        val i = row + x
                        sr[n] = pr[i]
                        sg[n] = pg[i]
                        sb[n] = pb[i]
                        n++
                    }
                }
            }
        }
        sr.sort()
        sg.sort()
        sb.sort()
        val bgR = sr[cnt / 2]
        val bgG = sg[cnt / 2]
        val bgB = sb[cnt / 2]

        var emptyErr = 0f
        for (i in 0 until N * N) {
            val dr = pr[i] - bgR
            val dg = pg[i] - bgG
            val db = pb[i] - bgB
            emptyErr += dr * dr + dg * dg + db * db
        }
        emptyErr /= (N * N * 3).toFloat()
        if (emptyErr < EMPTY_ERR) return null

        val count = templates.size
        for (ti in 0 until count) {
            coarse[ti] = errorAt(templates[ti], 0, 0, bgR, bgG, bgB, pr, pg, pb)
        }
        // Take the best TOP_K sprites from the unshifted pass, then try small offsets on those.
        val top = IntArray(minOf(TOP_K, count))
        for (i in top.indices) {
            var bestI = -1
            var bestV = Float.MAX_VALUE
            for (ti in 0 until count) {
                var used = false
                for (j in 0 until i) if (top[j] == ti) { used = true; break }
                if (!used && coarse[ti] < bestV) {
                    bestV = coarse[ti]
                    bestI = ti
                }
            }
            top[i] = bestI
        }

        var bestErr = Float.MAX_VALUE
        var bestPiece: Piece? = null
        for (ti in top) {
            if (ti < 0) continue
            val t = templates[ti]
            for (dy in -SHIFT..SHIFT) {
                for (dx in -SHIFT..SHIFT) {
                    val e = if (dx == 0 && dy == 0) coarse[ti]
                    else errorAt(t, dx, dy, bgR, bgG, bgB, pr, pg, pb)
                    if (e < bestErr) {
                        bestErr = e
                        bestPiece = t.piece
                    }
                }
            }
        }
        if (bestPiece == null || bestErr > emptyErr * MAX_RATIO) return null
        return bestPiece
    }

    /** Mean squared RGB error between the square and the sprite composited over the background. */
    private fun errorAt(
        t: Template, dx: Int, dy: Int,
        bgR: Float, bgG: Float, bgB: Float,
        pr: FloatArray, pg: FloatArray, pb: FloatArray
    ): Float {
        var err = 0f
        val pc = t.pc
        val alpha = t.alpha
        for (y in 0 until N) {
            val sy = y - dy
            val row = y * N
            for (x in 0 until N) {
                val i = row + x
                val sx = x - dx
                var a = 0f
                var tr = 0f
                var tg = 0f
                var tb = 0f
                if (sx in 0 until N && sy in 0 until N) {
                    val j = sy * N + sx
                    a = alpha[j]
                    if (a > 0f) {
                        val j3 = j * 3
                        tr = pc[j3]
                        tg = pc[j3 + 1]
                        tb = pc[j3 + 2]
                    }
                }
                val inv = 1f - a
                val dr = pr[i] - (a * tr + inv * bgR)
                val dg = pg[i] - (a * tg + inv * bgG)
                val db = pb[i] - (a * tb + inv * bgB)
                err += dr * dr + dg * dg + db * db
            }
        }
        return err / (N * N * 3).toFloat()
    }
}
