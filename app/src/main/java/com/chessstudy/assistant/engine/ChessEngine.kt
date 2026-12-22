package com.chessstudy.assistant.engine

import kotlin.math.abs

const val PAWN = 1
const val KNIGHT = 2
const val BISHOP = 3
const val ROOK = 4
const val QUEEN = 5
const val KING = 6

data class Move(
    val from: Int,
    val to: Int,
    val promo: Int = 0,
    val enPassant: Boolean = false,
    val castle: Boolean = false,
    val captured: Int = 0
) {
    fun uci(): String {
        val base = squareName(from) + squareName(to)
        return if (promo != 0) base + pieceLetter(promo) else base
    }
}

fun squareName(sq: Int): String {
    val file = sq % 8
    val rank = 8 - sq / 8
    return "" + ('a' + file) + rank
}

fun squareFromName(name: String): Int {
    if (name.length < 2) return -1
    val file = name[0] - 'a'
    val rank = name[1] - '0'
    if (file !in 0..7 || rank !in 1..8) return -1
    return (8 - rank) * 8 + file
}

fun pieceLetter(type: Int): Char = when (type) {
    PAWN -> 'p'
    KNIGHT -> 'n'
    BISHOP -> 'b'
    ROOK -> 'r'
    QUEEN -> 'q'
    KING -> 'k'
    else -> '?'
}

fun charToPiece(ch: Char): Int {
    val lower = ch.lowercaseChar()
    val type = when (lower) {
        'p' -> PAWN
        'n' -> KNIGHT
        'b' -> BISHOP
        'r' -> ROOK
        'q' -> QUEEN
        'k' -> KING
        else -> 0
    }
    return if (ch.isUpperCase()) type else -type
}

class Board {
    var sq = IntArray(64)
    var whiteToMove = true
    var castling = 0
    var epSquare = -1
    var halfmove = 0
    var fullmove = 1

    fun copy(): Board {
        val b = Board()
        b.sq = sq.copyOf()
        b.whiteToMove = whiteToMove
        b.castling = castling
        b.epSquare = epSquare
        b.halfmove = halfmove
        b.fullmove = fullmove
        return b
    }

    fun setFen(fen: String) {
        sq.fill(0)
        val parts = fen.trim().split(Regex("\\s+"))
        val placement = parts.getOrElse(0) { "8/8/8/8/8/8/8/8" }
        var idx = 0
        for (ch in placement) {
            if (ch == '/') continue
            if (ch.isDigit()) {
                idx += ch.digitToInt()
            } else if (idx < 64) {
                sq[idx++] = charToPiece(ch)
            }
        }
        whiteToMove = parts.getOrNull(1) != "b"
        castling = 0
        val cr = parts.getOrNull(2) ?: "-"
        if ('K' in cr) castling = castling or 1
        if ('Q' in cr) castling = castling or 2
        if ('k' in cr) castling = castling or 4
        if ('q' in cr) castling = castling or 8
        val ep = parts.getOrNull(3) ?: "-"
        epSquare = if (ep.length == 2) squareFromName(ep) else -1
        halfmove = parts.getOrNull(4)?.toIntOrNull() ?: 0
        fullmove = parts.getOrNull(5)?.toIntOrNull() ?: 1
    }
}

object Rules {
    private val KNIGHT_D = arrayOf(
        intArrayOf(-2, -1), intArrayOf(-2, 1), intArrayOf(-1, -2), intArrayOf(-1, 2),
        intArrayOf(1, -2), intArrayOf(1, 2), intArrayOf(2, -1), intArrayOf(2, 1)
    )
    private val KING_D = arrayOf(
        intArrayOf(-1, -1), intArrayOf(-1, 0), intArrayOf(-1, 1), intArrayOf(0, -1),
        intArrayOf(0, 1), intArrayOf(1, -1), intArrayOf(1, 0), intArrayOf(1, 1)
    )
    private val BISHOP_D = arrayOf(
        intArrayOf(-1, -1), intArrayOf(-1, 1), intArrayOf(1, -1), intArrayOf(1, 1)
    )
    private val ROOK_D = arrayOf(
        intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1)
    )

    private fun inBounds(r: Int, c: Int) = r in 0..7 && c in 0..7

    fun kingSquare(b: Board, white: Boolean): Int {
        val want = if (white) KING else -KING
        for (i in 0 until 64) if (b.sq[i] == want) return i
        return -1
    }

    fun isAttacked(b: Board, target: Int, byWhite: Boolean): Boolean {
        if (target < 0) return false
        val tr = target / 8
        val tc = target % 8
        val pawnRow = if (byWhite) tr + 1 else tr - 1
        val pawn = if (byWhite) PAWN else -PAWN
        for (dc in intArrayOf(-1, 1)) {
            val pc = tc + dc
            if (inBounds(pawnRow, pc) && b.sq[pawnRow * 8 + pc] == pawn) return true
        }
        val knight = if (byWhite) KNIGHT else -KNIGHT
        for (d in KNIGHT_D) {
            val nr = tr + d[0]
            val nc = tc + d[1]
            if (inBounds(nr, nc) && b.sq[nr * 8 + nc] == knight) return true
        }
        val king = if (byWhite) KING else -KING
        for (d in KING_D) {
            val nr = tr + d[0]
            val nc = tc + d[1]
            if (inBounds(nr, nc) && b.sq[nr * 8 + nc] == king) return true
        }
        val bishop = if (byWhite) BISHOP else -BISHOP
        val rook = if (byWhite) ROOK else -ROOK
        val queen = if (byWhite) QUEEN else -QUEEN
        for (d in BISHOP_D) {
            var nr = tr + d[0]
            var nc = tc + d[1]
            while (inBounds(nr, nc)) {
                val p = b.sq[nr * 8 + nc]
                if (p != 0) {
                    if (p == bishop || p == queen) return true
                    break
                }
                nr += d[0]
                nc += d[1]
            }
        }
        for (d in ROOK_D) {
            var nr = tr + d[0]
            var nc = tc + d[1]
            while (inBounds(nr, nc)) {
                val p = b.sq[nr * 8 + nc]
                if (p != 0) {
                    if (p == rook || p == queen) return true
                    break
                }
                nr += d[0]
                nc += d[1]
            }
        }
        return false
    }

    fun inCheck(b: Board): Boolean {
        val ks = kingSquare(b, b.whiteToMove)
        return isAttacked(b, ks, !b.whiteToMove)
    }

    fun pseudoMoves(b: Board): List<Move> {
        val moves = ArrayList<Move>(64)
        val white = b.whiteToMove
        for (from in 0 until 64) {
            val p = b.sq[from]
            if (p == 0 || (p > 0) != white) continue
            val type = abs(p)
            val r = from / 8
            val c = from % 8
            when (type) {
                PAWN -> {
                    val dir = if (white) -1 else 1
                    val startRow = if (white) 6 else 1
                    val promoRow = if (white) 0 else 7
                    val oneR = r + dir
                    if (inBounds(oneR, c) && b.sq[oneR * 8 + c] == 0) {
                        val to = oneR * 8 + c
                        if (oneR == promoRow) {
                            moves.add(Move(from, to, QUEEN))
                            moves.add(Move(from, to, KNIGHT))
                        } else {
                            moves.add(Move(from, to))
                            if (r == startRow) {
                                val to2 = (r + 2 * dir) * 8 + c
                                if (b.sq[to2] == 0) moves.add(Move(from, to2))
                            }
                        }
                    }
                    for (dc in intArrayOf(-1, 1)) {
                        val nr = r + dir
                        val nc = c + dc
                        if (!inBounds(nr, nc)) continue
                        val to = nr * 8 + nc
                        val t = b.sq[to]
                        if (t != 0 && (t > 0) != white) {
                            if (nr == promoRow) {
                                moves.add(Move(from, to, QUEEN, captured = t))
                                moves.add(Move(from, to, KNIGHT, captured = t))
                            } else {
                                moves.add(Move(from, to, captured = t))
                            }
                        } else if (t == 0 && to == b.epSquare) {
                            moves.add(Move(from, to, enPassant = true, captured = if (white) -PAWN else PAWN))
                        }
                    }
                }
                KNIGHT -> {
                    for (d in KNIGHT_D) {
                        val nr = r + d[0]
                        val nc = c + d[1]
                        if (!inBounds(nr, nc)) continue
                        val to = nr * 8 + nc
                        val t = b.sq[to]
                        if (t == 0 || (t > 0) != white) moves.add(Move(from, to, captured = t))
                    }
                }
                BISHOP, ROOK, QUEEN -> {
                    val dirs = when (type) {
                        BISHOP -> BISHOP_D
                        ROOK -> ROOK_D
                        else -> BISHOP_D + ROOK_D
                    }
                    for (d in dirs) {
                        var nr = r + d[0]
                        var nc = c + d[1]
                        while (inBounds(nr, nc)) {
                            val to = nr * 8 + nc
                            val t = b.sq[to]
                            if (t == 0) {
                                moves.add(Move(from, to))
                            } else {
                                if ((t > 0) != white) moves.add(Move(from, to, captured = t))
                                break
                            }
                            nr += d[0]
                            nc += d[1]
                        }
                    }
                }
                KING -> {
                    for (d in KING_D) {
                        val nr = r + d[0]
                        val nc = c + d[1]
                        if (!inBounds(nr, nc)) continue
                        val to = nr * 8 + nc
                        val t = b.sq[to]
                        if (t == 0 || (t > 0) != white) moves.add(Move(from, to, captured = t))
                    }
                    if (white && from == 60) {
                        if ((b.castling and 1) != 0 && b.sq[61] == 0 && b.sq[62] == 0 && b.sq[63] == ROOK &&
                            !isAttacked(b, 60, false) && !isAttacked(b, 61, false) && !isAttacked(b, 62, false)
                        ) moves.add(Move(60, 62, castle = true))
                        if ((b.castling and 2) != 0 && b.sq[59] == 0 && b.sq[58] == 0 && b.sq[57] == 0 && b.sq[56] == ROOK &&
                            !isAttacked(b, 60, false) && !isAttacked(b, 59, false) && !isAttacked(b, 58, false)
                        ) moves.add(Move(60, 58, castle = true))
                    } else if (!white && from == 4) {
                        if ((b.castling and 4) != 0 && b.sq[5] == 0 && b.sq[6] == 0 && b.sq[7] == -ROOK &&
                            !isAttacked(b, 4, true) && !isAttacked(b, 5, true) && !isAttacked(b, 6, true)
                        ) moves.add(Move(4, 6, castle = true))
                        if ((b.castling and 8) != 0 && b.sq[3] == 0 && b.sq[2] == 0 && b.sq[1] == 0 && b.sq[0] == -ROOK &&
                            !isAttacked(b, 4, true) && !isAttacked(b, 3, true) && !isAttacked(b, 2, true)
                        ) moves.add(Move(4, 2, castle = true))
                    }
                }
            }
        }
        return moves
    }

    fun makeMove(b: Board, m: Move): Board {
        val n = b.copy()
        val white = b.whiteToMove
        val p = n.sq[m.from]
        n.sq[m.from] = 0
        n.sq[m.to] = p
        if (m.enPassant) {
            val capSq = if (white) m.to + 8 else m.to - 8
            n.sq[capSq] = 0
        }
        if (m.promo != 0) {
            n.sq[m.to] = if (white) m.promo else -m.promo
        }
        if (m.castle) {
            when {
                m.from == 60 && m.to == 62 -> {
                    n.sq[61] = n.sq[63]
                    n.sq[63] = 0
                }
                m.from == 60 && m.to == 58 -> {
                    n.sq[59] = n.sq[56]
                    n.sq[56] = 0
                }
                m.from == 4 && m.to == 6 -> {
                    n.sq[5] = n.sq[7]
                    n.sq[7] = 0
                }
                m.from == 4 && m.to == 2 -> {
                    n.sq[3] = n.sq[0]
                    n.sq[0] = 0
                }
            }
        }
        var cr = n.castling
        if (m.from == 60 || m.to == 60) cr = cr and 1.inv() and 2.inv()
        if (m.from == 63 || m.to == 63) cr = cr and 1.inv()
        if (m.from == 56 || m.to == 56) cr = cr and 2.inv()
        if (m.from == 4 || m.to == 4) cr = cr and 4.inv() and 8.inv()
        if (m.from == 7 || m.to == 7) cr = cr and 4.inv()
        if (m.from == 0 || m.to == 0) cr = cr and 8.inv()
        n.castling = cr
        n.epSquare = if (abs(p) == PAWN && abs(m.to - m.from) == 16) (m.from + m.to) / 2 else -1
        n.halfmove = if (abs(p) == PAWN || m.captured != 0) 0 else b.halfmove + 1
        n.fullmove = if (white) b.fullmove else b.fullmove + 1
        n.whiteToMove = !white
        return n
    }

    fun legalMoves(b: Board): List<Move> {
        val result = ArrayList<Move>(48)
        val white = b.whiteToMove
        for (m in pseudoMoves(b)) {
            val n = makeMove(b, m)
            val ks = kingSquare(n, white)
            if (!isAttacked(n, ks, !white)) result.add(m)
        }
        return result
    }
}

object Evaluator {
    fun evaluate(b: Board): Int {
        var score = 0
        for (i in 0 until 64) {
            val p = b.sq[i]
            if (p == 0) continue
            val type = abs(p)
            val white = p > 0
            val r = i / 8
            val c = i % 8
            val relRow = if (white) 7 - r else r
            val center = ((3.5 - abs(c - 3.5)) + (3.5 - abs(r - 3.5))).toInt()
            val v = when (type) {
                PAWN -> 100 + relRow * 8 + center * 2
                KNIGHT -> 320 + center * 14
                BISHOP -> 330 + center * 6
                ROOK -> 500 + relRow * 2
                QUEEN -> 900 + center * 2
                KING -> if (relRow <= 1) 0 else -(relRow - 1) * 12
                else -> 0
            }
            score += if (white) v else -v
        }
        return score
    }

    fun forSideToMove(b: Board): Int = if (b.whiteToMove) evaluate(b) else -evaluate(b)
}

class Search(private val root: Board) {
    companion object {
        const val INF = 1_000_000
        const val MATE = 100_000
    }

    private var deadline = 0L
    private var aborted = false
    private var nodes = 0

    private fun orderMoves(moves: List<Move>): List<Move> {
        return moves.sortedByDescending { m ->
            var s = 0
            if (m.captured != 0) s += 10_000 + abs(m.captured) * 10
            if (m.promo != 0) s += 9_000 + m.promo * 10
            s
        }
    }

    fun findBestMove(maxDepth: Int, timeLimitMs: Long): Move? {
        deadline = System.currentTimeMillis() + timeLimitMs
        val legal = Rules.legalMoves(root)
        if (legal.isEmpty()) return null
        val ordered = orderMoves(legal)
        var best = ordered[0]
        var bestScore = -INF
        for (depth in 1..maxDepth) {
            aborted = false
            var iterBest = best
            var iterScore = -INF
            var alpha = -INF
            for (m in orderMoves(legal)) {
                if (aborted) break
                val child = Rules.makeMove(root, m)
                val score = -negamax(child, depth - 1, -INF, -alpha, 1)
                if (aborted) break
                if (score > iterScore) {
                    iterScore = score
                    iterBest = m
                }
                if (score > alpha) alpha = score
            }
            if (!aborted) {
                best = iterBest
                bestScore = iterScore
            }
            if (abs(bestScore) > MATE - 100) break
            if (System.currentTimeMillis() >= deadline) break
        }
        return best
    }

    private fun negamax(b: Board, depth: Int, alpha0: Int, beta: Int, ply: Int): Int {
        nodes++
        if ((nodes and 2047) == 0 && System.currentTimeMillis() >= deadline) {
            aborted = true
            return 0
        }
        val moves = Rules.legalMoves(b)
        if (moves.isEmpty()) {
            return if (Rules.inCheck(b)) -MATE + ply else 0
        }
        if (depth <= 0) return Evaluator.forSideToMove(b)
        var alpha = alpha0
        for (m in orderMoves(moves)) {
            val child = Rules.makeMove(b, m)
            val score = -negamax(child, depth - 1, -beta, -alpha, ply + 1)
            if (aborted) return 0
            if (score >= beta) return beta
            if (score > alpha) alpha = score
        }
        return alpha
    }
}

/**
 * Small UCI-style wrapper around the built-in pure Kotlin engine.
 * send("position fen ...") / send("go depth 12") -> "bestmove e2e4"
 */
class UciEngine {
    private var board = Board()
    private var depth = 12
    private var movetimeMs = 4000L

    fun send(command: String): String? {
        val cmd = command.trim()
        return when {
            cmd == "uci" -> "uciok"
            cmd == "isready" -> "readyok"
            cmd.startsWith("position fen ") -> {
                board.setFen(cmd.removePrefix("position fen ").trim())
                null
            }
            cmd.startsWith("go") -> {
                val tokens = cmd.split(Regex("\\s+"))
                var i = 1
                while (i < tokens.size) {
                    when (tokens[i]) {
                        "depth" -> {
                            depth = tokens.getOrNull(i + 1)?.toIntOrNull() ?: depth
                            i++
                        }
                        "movetime" -> {
                            movetimeMs = tokens.getOrNull(i + 1)?.toLongOrNull() ?: movetimeMs
                            i++
                        }
                    }
                    i++
                }
                val best = Search(board.copy()).findBestMove(depth, movetimeMs)
                "bestmove " + (best?.uci() ?: "0000")
            }
            else -> null
        }
    }

    fun bestMove(fen: String, depth: Int = 12, timeLimitMs: Long = 4000L): String {
        send("position fen $fen")
        val reply = send("go depth $depth movetime $timeLimitMs") ?: "bestmove 0000"
        return reply.removePrefix("bestmove").trim().ifEmpty { "0000" }
    }
}
