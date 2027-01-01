package com.blockblast.assistant.core

import android.os.SystemClock

/**
 * High-speed exact 64-bit bitboard solver for Block Blast.
 *
 * Evaluates all legal permutations (up to 3! = 6) of the available tray pieces,
 * simulating immediate row/column clears after each placement and scoring final
 * board states using high-score Block Blast heuristics:
 *  - All-pieces-fit survival guarantee
 *  - Combo streak preservation (at least 1 clear per 3-piece round)
 *  - Multi-line simultaneous clear bonus
 *  - Open 3x3 pocket preservation (for 3x3 killer square)
 *  - Open 5-cell horizontal/vertical runs (for 1x5 / 5x1 bars)
 *  - Minimal isolated 1x1 holes and low bumpiness (row/column transitions)
 *  - Near-complete (7/8) rows & columns setup for the next combo
 */
object BlockBlastSolver {

    private val ROW_MASKS = LongArray(8) { r -> 0xFFL shl (r * 8) }
    private val COL_MASKS = LongArray(8) { c ->
        var m = 0L
        for (r in 0 until 8) m = m or (1L shl (r * 8 + c))
        m
    }

    private data class CandidatePlacement(
        val row: Int,
        val col: Int,
        val mask: Long
    )

    private class SearchState(val prioritizeCombo: Boolean) {
        var bestScore = Float.NEGATIVE_INFINITY
        var bestCount = 0
        var bestSteps: List<MoveStep> = emptyList()
        var bestTotalLines = 0
        var bestBoardAfter = 0L
        var nodes = 0
        val currentSteps = arrayOfNulls<MoveStep>(3)
    }

    fun solve(boardMask: Long, pieces: List<Piece>, prioritizeCombo: Boolean = true): SolveResult {
        val startMs = SystemClock.elapsedRealtime()
        if (pieces.isEmpty()) {
            return SolveResult(
                steps = emptyList(),
                totalLinesCleared = 0,
                clearedInRound = false,
                scoreEstimate = 0f,
                fitAllPieces = true,
                boardAfterAll = boardMask,
                solveTimeMs = 0L,
                nodesEvaluated = 0
            )
        }

        val limitedPieces = pieces.take(3)
        val n = limitedPieces.size
        val state = SearchState(prioritizeCombo)

        // Precompute shifted bitmasks for each piece once
        val piecePlacements = limitedPieces.map { piece ->
            val maxR = 8 - piece.height
            val maxC = 8 - piece.width
            val list = ArrayList<CandidatePlacement>((maxR + 1) * (maxC + 1))
            if (maxR >= 0 && maxC >= 0) {
                var baseMask = 0L
                for ((pr, pc) in piece.cells) {
                    baseMask = baseMask or (1L shl (pr * 8 + pc))
                }
                for (r in 0..maxR) {
                    for (c in 0..maxC) {
                        list.add(CandidatePlacement(r, c, baseMask shl (r * 8 + c)))
                    }
                }
            }
            list
        }

        val permutations = generatePermutations(n)
        for (perm in permutations) {
            searchRecursive(
                state = state,
                board = boardMask,
                pieces = limitedPieces,
                placementsByPiece = piecePlacements,
                perm = perm,
                depth = 0,
                totalLines = 0,
                multiLineBonus = 0f
            )
        }

        val elapsed = SystemClock.elapsedRealtime() - startMs
        return SolveResult(
            steps = state.bestSteps,
            totalLinesCleared = state.bestTotalLines,
            clearedInRound = state.bestTotalLines > 0,
            scoreEstimate = state.bestScore,
            fitAllPieces = state.bestCount == n,
            boardAfterAll = state.bestBoardAfter,
            solveTimeMs = elapsed,
            nodesEvaluated = state.nodes
        )
    }

    private fun searchRecursive(
        state: SearchState,
        board: Long,
        pieces: List<Piece>,
        placementsByPiece: List<List<CandidatePlacement>>,
        perm: IntArray,
        depth: Int,
        totalLines: Int,
        multiLineBonus: Float
    ) {
        if (depth == perm.size) {
            evaluateCandidate(state, board, depth, totalLines, multiLineBonus)
            return
        }

        val pieceIdx = perm[depth]
        val piece = pieces[pieceIdx]
        val candidates = placementsByPiece[pieceIdx]
        var placedAny = false

        for (i in candidates.indices) {
            val cand = candidates[i]
            if ((board and cand.mask) != 0L) continue
            placedAny = true
            state.nodes++

            val merged = board or cand.mask
            val (afterClear, linesCleared) = clearFullLines(merged)

            val stepMultiBonus = when {
                linesCleared >= 4 -> 180f
                linesCleared == 3 -> 95f
                linesCleared == 2 -> 42f
                else -> 0f
            }

            val placedCells = piece.cells.map { (pr, pc) -> (cand.row + pr) to (cand.col + pc) }
            state.currentSteps[depth] = MoveStep(
                orderNumber = depth + 1,
                piece = piece,
                targetRow = cand.row,
                targetCol = cand.col,
                linesCleared = linesCleared,
                boardAfter = afterClear,
                placedCells = placedCells
            )

            searchRecursive(
                state = state,
                board = afterClear,
                pieces = pieces,
                placementsByPiece = placementsByPiece,
                perm = perm,
                depth = depth + 1,
                totalLines = totalLines + linesCleared,
                multiLineBonus = multiLineBonus + stepMultiBonus
            )
        }

        // If no placement worked for this piece, still record partial best so user isn't left blank.
        if (!placedAny && depth > 0) {
            evaluateCandidate(state, board, depth, totalLines, multiLineBonus)
        }
    }

    private fun evaluateCandidate(
        state: SearchState,
        boardAfter: Long,
        count: Int,
        totalLines: Int,
        multiLineBonus: Float
    ) {
        val boardScore = evaluateBoard(boardAfter)
        val survivalBonus = count * 10000f
        val comboBonus = if (totalLines > 0) {
            if (state.prioritizeCombo) 260f + totalLines * 65f else 90f + totalLines * 45f
        } else {
            0f
        }
        val totalScore = survivalBonus + comboBonus + multiLineBonus + boardScore

        if (count > state.bestCount || (count == state.bestCount && totalScore > state.bestScore)) {
            state.bestCount = count
            state.bestScore = totalScore
            state.bestTotalLines = totalLines
            state.bestBoardAfter = boardAfter
            val snapshot = ArrayList<MoveStep>(count)
            for (i in 0 until count) {
                state.currentSteps[i]?.let { snapshot.add(it) }
            }
            state.bestSteps = snapshot
        }
    }

    /**
     * Clears any full 8-cell rows and columns simultaneously and returns (newBoard, linesCleared).
     */
    fun clearFullLines(board: Long): Pair<Long, Int> {
        var clearMask = 0L
        var lines = 0
        for (r in 0 until 8) {
            val rm = ROW_MASKS[r]
            if ((board and rm) == rm) {
                clearMask = clearMask or rm
                lines++
            }
        }
        for (c in 0 until 8) {
            val cm = COL_MASKS[c]
            if ((board and cm) == cm) {
                clearMask = clearMask or cm
                lines++
            }
        }
        return (board and clearMask.inv()) to lines
    }

    /**
     * Evaluates an 8x8 board state for survival, cleanliness, and future combo potential.
     */
    private fun evaluateBoard(board: Long): Float {
        val filled = java.lang.Long.bitCount(board)
        val empty = 64 - filled
        var score = empty * 7.5f

        // Count row & col transitions (lower = smoother, flatter board)
        var transitions = 0
        var nearCompleteLines = 0
        var open5Runs = 0

        for (r in 0 until 8) {
            val rowBits = ((board ushr (r * 8)) and 0xFFL).toInt()
            val cnt = Integer.bitCount(rowBits)
            if (cnt == 7) nearCompleteLines++
            else if (cnt == 6) score += 2.5f

            var prev = 1 // border treated as filled for edge discipline
            var run = 0
            for (c in 0 until 8) {
                val cur = (rowBits ushr c) and 1
                if (cur != prev) transitions++
                prev = cur
                if (cur == 0) {
                    run++
                    if (run == 5) open5Runs++
                } else {
                    run = 0
                }
            }
            if (prev == 0) transitions++
        }

        for (c in 0 until 8) {
            var cnt = 0
            var prev = 1
            var run = 0
            for (r in 0 until 8) {
                val cur = ((board ushr (r * 8 + c)) and 1L).toInt()
                cnt += cur
                if (cur != prev) transitions++
                prev = cur
                if (cur == 0) {
                    run++
                    if (run == 5) open5Runs++
                } else {
                    run = 0
                }
            }
            if (prev == 0) transitions++
            if (cnt == 7) nearCompleteLines++
            else if (cnt == 6) score += 2.5f
        }

        score -= transitions * 2.1f
        score += nearCompleteLines * 14f
        score += open5Runs * 5.5f

        // Count isolated 1x1 holes and open 3x3 pockets (huge for survival!)
        var isolatedHoles = 0
        var open3x3 = 0
        var open2x2 = 0

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val occ = ((board ushr (r * 8 + c)) and 1L) != 0L
                if (!occ) {
                    val up = r == 0 || ((board ushr ((r - 1) * 8 + c)) and 1L) != 0L
                    val dn = r == 7 || ((board ushr ((r + 1) * 8 + c)) and 1L) != 0L
                    val lf = c == 0 || ((board ushr (r * 8 + (c - 1))) and 1L) != 0L
                    val rt = c == 7 || ((board ushr (r * 8 + (c + 1))) and 1L) != 0L
                    if (up && dn && lf && rt) isolatedHoles++
                }
                if (r <= 6 && c <= 6 && isRegionEmpty(board, r, c, 2, 2)) open2x2++
                if (r <= 5 && c <= 5 && isRegionEmpty(board, r, c, 3, 3)) open3x3++
            }
        }

        score -= isolatedHoles * 28f
        score += open2x2 * 2.2f
        if (open3x3 > 0) {
            score += 48f + minOf(open3x3, 12) * 3.0f
        } else {
            // Very dangerous to have zero 3x3 pockets
            score -= 65f
        }

        // Reward a clean completely empty board slightly
        if (filled == 0) score += 35f

        // Mild penalty when board gets dangerously crowded
        if (filled > 42) score -= (filled - 42) * 6.5f

        return score
    }

    private fun isRegionEmpty(board: Long, r0: Int, c0: Int, h: Int, w: Int): Boolean {
        for (r in r0 until r0 + h) {
            for (c in c0 until c0 + w) {
                if (((board ushr (r * 8 + c)) and 1L) != 0L) return false
            }
        }
        return true
    }

    private fun generatePermutations(n: Int): List<IntArray> = when (n) {
        1 -> listOf(intArrayOf(0))
        2 -> listOf(intArrayOf(0, 1), intArrayOf(1, 0))
        else -> listOf(
            intArrayOf(0, 1, 2),
            intArrayOf(0, 2, 1),
            intArrayOf(1, 0, 2),
            intArrayOf(1, 2, 0),
            intArrayOf(2, 0, 1),
            intArrayOf(2, 1, 0)
        )
    }
}
