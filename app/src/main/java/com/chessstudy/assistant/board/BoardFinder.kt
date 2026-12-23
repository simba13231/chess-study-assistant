package com.chessstudy.assistant.board

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs

/**
 * Finds the chess.com board on a full screen capture, so the frame can snap to it.
 * Supports the common chess.com board colors: green (default), brown and blue.
 * Runs on a downsampled copy of the screenshot. Returns null if no board is found.
 *
 * First the board pixels are collected to get a rough box, then the 8x8 grid is fitted
 * to the checkerboard pattern (light/dark corners of every cell), so a rough box that is
 * a bit too large or too small at an edge still gives exact square borders.
 */
object ChessComBoardFinder {

    private const val TOL = 20
    private const val TOL_CELL = 45

    // light R,G,B then dark R,G,B
    private val THEMES = arrayOf(
        intArrayOf(238, 238, 210, 118, 150, 86),   // green (chess.com default)
        intArrayOf(240, 217, 181, 181, 136, 99),   // brown
        intArrayOf(222, 227, 230, 140, 162, 173)   // blue
    )

    /**
     * Hardcoded board box for the chess.com app, used when no board is found.
     * The board uses the full screen width and is square. The top edge is at 31.4% of
     * the screen height (measured on the chess.com puzzle screen).
     */
    fun fallback(W: Int, H: Int): RectF {
        val size = W.toFloat()
        val top = (H * 0.314f).coerceIn(0f, maxOf(0f, H - size))
        return RectF(0f, top, size, top + size)
    }

    fun find(full: Bitmap): RectF? {
        val W = full.width
        val H = full.height
        val scale = maxOf(1, W / 270)
        val gw = W / scale
        val gh = H / scale
        if (gw < 40 || gh < 40) return null
        val small = Bitmap.createScaledBitmap(full, gw, gh, false)
        val px = IntArray(gw * gh)
        small.getPixels(px, 0, gw, 0, 0, gw, gh)
        if (small !== full) small.recycle()

        var bestScore = -1
        var best: RectF? = null
        for (theme in THEMES) {
            val lr = theme[0]; val lg = theme[1]; val lb = theme[2]
            val dr = theme[3]; val dg = theme[4]; val db = theme[5]
            val mask = BooleanArray(gw * gh)
            var minX = gw; var maxX = -1; var minY = gh; var maxY = -1; var count = 0
            for (y in 0 until gh) {
                val row = y * gw
                for (x in 0 until gw) {
                    val c = px[row + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val isLight = abs(r - lr) <= TOL && abs(g - lg) <= TOL && abs(b - lb) <= TOL
                    val isDark = !isLight && abs(r - dr) <= TOL && abs(g - dg) <= TOL && abs(b - db) <= TOL
                    if (isLight || isDark) {
                        mask[row + x] = true
                        count++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (count < 200) continue
            var x0 = minX; var x1 = maxX + 1; var y0 = minY; var y1 = maxY + 1

            // Trim sparse rows and columns (noise outside the board).
            for (pass in 0 until 2) {
                val bw0 = x1 - x0
                val bh0 = y1 - y0
                if (bw0 < 8 || bh0 < 8) break
                var nx0 = x1; var nx1 = x0; var ny0 = y1; var ny1 = y0
                for (x in x0 until x1) {
                    var c = 0
                    for (y in y0 until y1) if (mask[y * gw + x]) c++
                    if (c >= 0.22f * bh0) {
                        if (x < nx0) nx0 = x
                        if (x > nx1) nx1 = x
                    }
                }
                for (y in y0 until y1) {
                    var c = 0
                    for (x in x0 until x1) if (mask[y * gw + x]) c++
                    if (c >= 0.22f * bw0) {
                        if (y < ny0) ny0 = y
                        if (y > ny1) ny1 = y
                    }
                }
                if (nx1 < nx0 || ny1 < ny0) break
                x0 = nx0; x1 = nx1 + 1; y0 = ny0; y1 = ny1 + 1
            }
            val bw = x1 - x0
            val bh = y1 - y0
            if (bw < 8 || bh < 8) continue
            val ratio = bw.toFloat() / bh
            if (ratio < 0.90f || ratio > 1.10f) continue
            if (bw * scale < 0.45f * W) continue
            var matched = 0
            for (y in y0 until y1) {
                val row = y * gw
                for (x in x0 until x1) if (mask[row + x]) matched++
            }
            if (matched < 0.45f * bw * bh) continue

            // Fit the 8x8 grid to the checkerboard pattern around the rough box. Keep the
            // box as it is when the fit is only about equal (the fit can drift a few pixels
            // on a flat score). Use the fit only when it is clearly better.
            val l0 = x0.toFloat()
            val t0 = y0.toFloat()
            val s0 = (bw + bh) / 2f
            val baseScore = gridScore(px, gw, gh, theme, l0, t0, s0)
            val grid = fitGrid(px, gw, gh, theme, l0, t0, s0)
            val useFit = grid[3].toInt() > baseScore + 15
            val score = if (useFit) grid[3].toInt() else baseScore
            if (score < 160) continue
            if (score > bestScore) {
                bestScore = score
                val gl = if (useFit) grid[0] else l0
                val gt = if (useFit) grid[1] else t0
                val gs = if (useFit) grid[2] else s0
                val sx = W.toFloat() / gw
                val sy = H.toFloat() / gh
                best = RectF(gl * sx, gt * sy, (gl + gs) * sx, (gt + gs) * sy)
            }
        }
        return best
    }

    /**
     * Search for the board left, top and square size that make the cell corners show the
     * expected light/dark colors best. Returns [left, top, size, score] in small pixels.
     */
    private fun fitGrid(
        px: IntArray, gw: Int, gh: Int, theme: IntArray,
        l0: Float, t0: Float, s0: Float
    ): FloatArray {
        var bestL = l0
        var bestT = t0
        var bestS = s0
        var bestScore = gridScore(px, gw, gh, theme, l0, t0, s0).toFloat()

        val span = s0 * 0.14f
        val step0 = s0 / 16f
        var l = l0 - span
        while (l <= l0 + span + 0.001f) {
            var t = t0 - span
            while (t <= t0 + span + 0.001f) {
                var s = s0 * 0.86f
                while (s <= s0 * 1.14f + 0.001f) {
                    val sc = gridScore(px, gw, gh, theme, l, t, s).toFloat()
                    if (sc > bestScore) {
                        bestScore = sc
                        bestL = l
                        bestT = t
                        bestS = s
                    }
                    s += step0
                }
                t += step0
            }
            l += step0
        }

        // Local refinement around the best coarse result.
        var step = step0 / 2f
        while (step >= 0.5f) {
            var improved = true
            while (improved) {
                improved = false
                for (dl in -1..1) {
                    for (dt in -1..1) {
                        for (ds in -1..1) {
                            if (dl == 0 && dt == 0 && ds == 0) continue
                            val nl = bestL + dl * step
                            val nt = bestT + dt * step
                            val ns = bestS + ds * step
                            val sc = gridScore(px, gw, gh, theme, nl, nt, ns).toFloat()
                            if (sc > bestScore) {
                                bestScore = sc
                                bestL = nl
                                bestT = nt
                                bestS = ns
                                improved = true
                            }
                        }
                    }
                }
            }
            step /= 2f
        }
        return floatArrayOf(bestL, bestT, bestS, bestScore)
    }

    /** Checkerboard match score of a candidate grid: up to 4 points for each of the 64 cells. */
    private fun gridScore(
        px: IntArray, gw: Int, gh: Int, theme: IntArray,
        l: Float, t: Float, s: Float
    ): Int {
        if (l < -s / 8f || t < -s / 8f) return 0
        val lr = theme[0]; val lg = theme[1]; val lb = theme[2]
        val dr = theme[3]; val dg = theme[4]; val db = theme[5]
        val cell = s / 8f
        if (cell < 2f) return 0
        var score = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val light = (r + c) % 2 == 0
                val tr = if (light) lr else dr
                val tg = if (light) lg else dg
                val tb = if (light) lb else db
                var hit = 0
                for (py in 0 until 2) {
                    val y = (t + (r + if (py == 0) 0.12f else 0.88f) * cell).toInt()
                    if (y < 0 || y >= gh) continue
                    val row = y * gw
                    for (ix in 0 until 2) {
                        val x = (l + (c + if (ix == 0) 0.12f else 0.88f) * cell).toInt()
                        if (x < 0 || x >= gw) continue
                        val col = px[row + x]
                        val cr = (col shr 16) and 0xFF
                        val cg = (col shr 8) and 0xFF
                        val cb = col and 0xFF
                        if (abs(cr - tr) <= TOL_CELL && abs(cg - tg) <= TOL_CELL && abs(cb - tb) <= TOL_CELL) hit++
                    }
                }
                score += hit
            }
        }
        return score
    }
}
