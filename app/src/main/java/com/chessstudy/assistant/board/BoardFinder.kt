package com.chessstudy.assistant.board

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs

/**
 * Finds the chess.com board on a full screen capture, so the frame can snap to it.
 * Supports the common chess.com board colors: green (default), brown and blue.
 * Runs on a downsampled copy of the screenshot. Returns null if no board is found;
 * the manual calibration frame is used then.
 */
object ChessComBoardFinder {

    private const val TOL = 30
    private const val TOL_CELL = 45

    // light R,G,B then dark R,G,B
    private val THEMES = arrayOf(
        intArrayOf(238, 238, 210, 118, 150, 86),   // green (chess.com default)
        intArrayOf(240, 217, 181, 181, 136, 99),   // brown
        intArrayOf(222, 227, 230, 140, 162, 173)   // blue
    )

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

        var bestArea = 0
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
            if (ratio < 0.97f || ratio > 1.03f) continue
            if (bw * scale < 0.45f * W) continue
            var matched = 0
            for (y in y0 until y1) {
                val row = y * gw
                for (x in x0 until x1) if (mask[row + x]) matched++
            }
            if (matched < 0.45f * bw * bh) continue

            // Checker test: the top-left corner of every cell must show the expected square color.
            var good = 0
            for (r in 0 until 8) {
                for (c in 0 until 8) {
                    val cx = x0 + ((c + 0.10f) * bw / 8f).toInt()
                    val cy = y0 + ((r + 0.10f) * bh / 8f).toInt()
                    if (cx >= gw || cy >= gh) continue
                    val col = px[cy * gw + cx]
                    val cr = (col shr 16) and 0xFF
                    val cg = (col shr 8) and 0xFF
                    val cb = col and 0xFF
                    val lightCell = (r + c) % 2 == 0
                    val tr = if (lightCell) lr else dr
                    val tg = if (lightCell) lg else dg
                    val tb = if (lightCell) lb else db
                    if (abs(cr - tr) <= TOL_CELL && abs(cg - tg) <= TOL_CELL && abs(cb - tb) <= TOL_CELL) good++
                }
            }
            if (good < 52) continue

            val area = bw * bh
            if (area > bestArea) {
                bestArea = area
                val sx = W.toFloat() / gw
                val sy = H.toFloat() / gh
                best = RectF(x0 * sx, y0 * sy, x1 * sx, y1 * sy)
            }
        }
        return best
    }
}
