package com.blockblast.assistant.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin pixel computer vision engine for Block Blast.
 *
 * Calibrated directly on standard Block Blast layouts (including classic slate-blue
 * and darker themes):
 *  1. Samples background color from bottom margin.
 *  2. Locates the large square 8x8 board container in the middle band.
 *  3. Insets past the thin board frame to obtain the exact inner 8x8 grid.
 *  4. Samples each cell center (3x3 average) and compares against the estimated
 *     empty-cell slate color + saturation threshold.
 *  5. Scans the 3 horizontal tray thirds below the board, ignores grey drop shadows,
 *     and reconstructs each polyomino shape matrix using trayCell ≈ 0.47 * boardCell.
 */
object ScreenAnalyzer {

    fun analyze(bitmap: Bitmap): DetectedGame? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 200 || h < 400) return null

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val bg = pixels[clamp(h * 92 / 100, 0, h - 1) * w + w / 2]
        val outerBoard = findBoardOuterBounds(pixels, w, h, bg) ?: return null

        val outerW = outerBoard.width()
        val outerH = outerBoard.height()
        // Sanity check: Block Blast board is roughly square and wide across the screen.
        if (outerW < w * 0.65f || outerH < w * 0.65f) return null
        val aspect = outerW / outerH
        if (aspect < 0.88f || aspect > 1.15f) return null

        // Inset past the subtle outer border (~1.4% of board width, ~6px on 421px board).
        val inset = outerW * 0.014f
        val innerBoard = RectF(
            outerBoard.left + inset,
            outerBoard.top + inset,
            outerBoard.right - inset,
            outerBoard.bottom - inset
        )

        val cellW = innerBoard.width() / 8f
        val cellH = innerBoard.height() / 8f

        // Estimate empty cell color as the darkest common low-saturation color inside the board.
        val emptyColor = estimateEmptyCellColor(pixels, w, h, innerBoard, cellW, cellH)

        var boardMask = 0L
        var animatingGlowCount = 0
        val patchOffset = max(1, (cellW * 0.10f).roundToInt())

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val cx = (innerBoard.left + (c + 0.5f) * cellW).roundToInt()
                val cy = (innerBoard.top + (r + 0.5f) * cellH).roundToInt()
                val avg = samplePatchAverage(pixels, w, h, cx, cy, patchOffset)
                val distEmpty = colorDist(avg, emptyColor)
                val sat = saturation(avg)
                val maxCh = maxChannel(avg)

                val filled = distEmpty > 38f && sat > 0.24f && maxCh > 115
                if (filled) {
                    boardMask = boardMask or (1L shl (r * 8 + c))
                }
                // Detect mid-clear glowing cells (bright unsaturated cyan/white flash)
                if (distEmpty > 70f && maxCh > 180 && sat < 0.22f) {
                    animatingGlowCount++
                }
            }
        }

        val isAnimating = animatingGlowCount >= 4
        val trayTop = (outerBoard.bottom + h * 0.018f).roundToInt().coerceIn(0, h - 1)
        val trayBottom = (h * 0.90f).roundToInt().coerceIn(trayTop + 1, h)
        val pieces = detectTrayPieces(pixels, w, h, bg, trayTop, trayBottom, cellW)

        return DetectedGame(
            boardMask = boardMask,
            boardRect = innerBoard,
            pieces = pieces,
            isAnimating = isAnimating,
            screenWidth = w,
            screenHeight = h,
            source = "local_cv"
        )
    }

    private fun findBoardOuterBounds(pixels: IntArray, w: Int, h: Int, bg: Int): RectF? {
        val yStart = (h * 0.16f).roundToInt()
        val yEnd = (h * 0.74f).roundToInt()
        val stepX = max(1, w / 200)

        var topY = -1
        var bottomY = -1
        for (y in yStart until yEnd step 2) {
            var diffCount = 0
            var total = 0
            val rowOffset = y * w
            var x = 0
            while (x < w) {
                total++
                if (colorDist(pixels[rowOffset + x], bg) > 25f) {
                    diffCount++
                }
                x += stepX
            }
            if (diffCount.toFloat() / total > 0.72f) {
                if (topY == -1) topY = y
                bottomY = y
            }
        }
        if (topY == -1 || bottomY - topY < w * 0.5f) return null

        var leftX = -1
        var rightX = -1
        for (x in 0 until w step 2) {
            var diffCount = 0
            var total = 0
            var y = topY
            while (y <= bottomY) {
                total++
                if (colorDist(pixels[y * w + x], bg) > 25f) {
                    diffCount++
                }
                y += 4
            }
            if (diffCount.toFloat() / total > 0.72f) {
                if (leftX == -1) leftX = x
                rightX = x
            }
        }
        if (leftX == -1 || rightX - leftX < w * 0.5f) return null

        return RectF(leftX.toFloat(), topY.toFloat(), rightX.toFloat(), bottomY.toFloat())
    }

    private fun estimateEmptyCellColor(
        pixels: IntArray,
        w: Int,
        h: Int,
        innerBoard: RectF,
        cellW: Float,
        cellH: Float
    ): Int {
        val candidates = ArrayList<Int>(64)
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val cx = (innerBoard.left + (c + 0.5f) * cellW).roundToInt()
                val cy = (innerBoard.top + (r + 0.5f) * cellH).roundToInt()
                val col = pixels[clamp(cy, 0, h - 1) * w + clamp(cx, 0, w - 1)]
                if (saturation(col) < 0.42f && maxChannel(col) < 140) {
                    candidates.add(col)
                }
            }
        }
        if (candidates.isEmpty()) return Color.rgb(58, 75, 91)

        var sumR = 0
        var sumG = 0
        var sumB = 0
        // Use the darkest 60% of low-saturation candidates to ignore shadows or edge anti-aliasing.
        candidates.sortBy { Color.red(it) + Color.green(it) + Color.blue(it) }
        val take = max(1, (candidates.size * 0.6f).roundToInt())
        for (i in 0 until take) {
            val col = candidates[i]
            sumR += Color.red(col)
            sumG += Color.green(col)
            sumB += Color.blue(col)
        }
        return Color.rgb(sumR / take, sumG / take, sumB / take)
    }

    private fun detectTrayPieces(
        pixels: IntArray,
        w: Int,
        h: Int,
        bg: Int,
        trayTop: Int,
        trayBottom: Int,
        boardCellW: Float
    ): List<Piece> {
        val pieces = mutableListOf<Piece>()
        val trayCellEstimate = boardCellW * 0.47f

        for (slot in 0 until 3) {
            val sx0 = (w * slot / 3f).roundToInt()
            val sx1 = (w * (slot + 1) / 3f).roundToInt()

            var minX = w
            var maxX = 0
            var minY = h
            var maxY = 0
            var found = false
            var colorSumR = 0L
            var colorSumG = 0L
            var colorSumB = 0L
            var colorSamples = 0L

            for (y in trayTop until trayBottom step 2) {
                val rowOff = y * w
                for (x in sx0 until sx1 step 2) {
                    val col = pixels[rowOff + x]
                    if (colorDist(col, bg) > 45f && saturation(col) > 0.23f && maxChannel(col) > 105) {
                        found = true
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                        colorSumR += Color.red(col)
                        colorSumG += Color.green(col)
                        colorSumB += Color.blue(col)
                        colorSamples++
                    }
                }
            }

            if (!found) continue
            val pw = (maxX - minX + 1).toFloat()
            val ph = (maxY - minY + 1).toFloat()
            if (pw < trayCellEstimate * 0.55f || ph < trayCellEstimate * 0.55f) continue

            val cols = (pw / trayCellEstimate).roundToInt().coerceIn(1, 5)
            val rows = (ph / trayCellEstimate).roundToInt().coerceIn(1, 5)

            val cells = mutableListOf<Pair<Int, Int>>()
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val cx = (minX + (c + 0.5f) * pw / cols).roundToInt()
                    val cy = (minY + (r + 0.5f) * ph / rows).roundToInt()
                    val col = samplePatchAverage(pixels, w, h, cx, cy, max(1, (trayCellEstimate * 0.12f).roundToInt()))
                    if (colorDist(col, bg) > 42f && saturation(col) > 0.22f && maxChannel(col) > 105) {
                        cells.add(r to c)
                    }
                }
            }

            if (cells.isEmpty()) continue

            // Re-normalize coordinates in case outer empty border crept in.
            val rMin = cells.minOf { it.first }
            val rMax = cells.maxOf { it.first }
            val cMin = cells.minOf { it.second }
            val cMax = cells.maxOf { it.second }
            val normCells = cells.map { (r, c) -> (r - rMin) to (c - cMin) }
            val normH = rMax - rMin + 1
            val normW = cMax - cMin + 1

            val avgColor = if (colorSamples > 0) {
                Color.rgb(
                    (colorSumR / colorSamples).toInt(),
                    (colorSumG / colorSamples).toInt(),
                    (colorSumB / colorSamples).toInt()
                )
            } else {
                Color.CYAN
            }

            pieces.add(
                Piece(
                    slotIndex = slot,
                    width = normW,
                    height = normH,
                    cells = normCells,
                    screenRect = RectF(minX.toFloat(), minY.toFloat(), maxX.toFloat(), maxY.toFloat()),
                    argbColor = avgColor
                )
            )
        }

        return pieces
    }

    private fun samplePatchAverage(pixels: IntArray, w: Int, h: Int, cx: Int, cy: Int, off: Int): Int {
        var r = 0
        var g = 0
        var b = 0
        var n = 0
        val offsets = intArrayOf(-off, 0, off)
        for (dy in offsets) {
            val y = clamp(cy + dy, 0, h - 1)
            val row = y * w
            for (dx in offsets) {
                val x = clamp(cx + dx, 0, w - 1)
                val col = pixels[row + x]
                r += Color.red(col)
                g += Color.green(col)
                b += Color.blue(col)
                n++
            }
        }
        return Color.rgb(r / n, g / n, b / n)
    }

    private fun colorDist(c1: Int, c2: Int): Float {
        val dr = (Color.red(c1) - Color.red(c2)).toFloat()
        val dg = (Color.green(c1) - Color.green(c2)).toFloat()
        val db = (Color.blue(c1) - Color.blue(c2)).toFloat()
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun saturation(c: Int): Float {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        return if (mx == 0) 0f else (mx - mn).toFloat() / mx.toFloat()
    }

    private fun maxChannel(c: Int): Int =
        max(Color.red(c), max(Color.green(c), Color.blue(c)))

    private fun clamp(v: Int, lo: Int, hi: Int): Int = max(lo, min(hi, v))
}
