package com.blockblast.assistant.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import com.blockblast.assistant.core.DetectedGame
import com.blockblast.assistant.core.MoveStep
import com.blockblast.assistant.core.SolveResult

/**
 * Full-screen click-through transparent overlay that paints the exact
 * placement sequence (1 -> 2 -> 3) directly over Block Blast.
 */
class GuideOverlayView(context: Context) : View(context) {

    private var game: DetectedGame? = null
    private var result: SolveResult? = null
    private var statusBanner: String? = null
    private var activeStepIndex: Int = -1 // highlights step currently being dragged

    private val stepColors = intArrayOf(
        Color.parseColor("#00E676"), // Step 1: Bright Green
        Color.parseColor("#FFD740"), // Step 2: Amber Gold
        Color.parseColor("#FF5252")  // Step 3: Coral Red
    )

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val boardOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.argb(120, 255, 255, 255)
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bannerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 20, 27, 36)
        style = Paint.Style.FILL
    }
    private val bannerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 38f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    fun showSolution(detectedGame: DetectedGame, solveResult: SolveResult) {
        game = detectedGame
        result = solveResult
        activeStepIndex = -1
        val srcTag = if (detectedGame.source == "gemini") " [Gemini]" else ""
        statusBanner = "${solveResult.summary}$srcTag"
        invalidate()
    }

    fun setActiveStep(stepIndex: Int) {
        activeStepIndex = stepIndex
        invalidate()
    }

    fun showMessage(msg: String) {
        game = null
        result = null
        activeStepIndex = -1
        statusBanner = msg
        invalidate()
    }

    fun clear() {
        game = null
        result = null
        activeStepIndex = -1
        statusBanner = null
        invalidate()
    }

    private val winLoc = IntArray(2)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val g = game
        val res = result
        if (g != null && res != null) {
            // Convert true screen coordinates (from MediaProjection) into this view's local coords.
            getLocationOnScreen(winLoc)
            val offsetX = winLoc[0].toFloat()
            val offsetY = winLoc[1].toFloat()

            canvas.save()
            canvas.translate(-offsetX, -offsetY)

            val scaleX = 1f
            val scaleY = 1f

            val boardRect = RectF(
                g.boardRect.left * scaleX,
                g.boardRect.top * scaleY,
                g.boardRect.right * scaleX,
                g.boardRect.bottom * scaleY
            )
            canvas.drawRect(boardRect, boardOutlinePaint)

            val cellW = boardRect.width() / 8f
            val cellH = boardRect.height() / 8f

            // Draw arrows first so cell silhouettes stay crisp on top
            for ((idx, step) in res.steps.withIndex()) {
                val baseColor = stepColors[idx % stepColors.size]
                val isHighlighted = activeStepIndex == -1 || activeStepIndex == idx
                val alpha = if (isHighlighted) 190 else 55
                drawStepArrow(canvas, step, boardRect, cellW, cellH, scaleX, scaleY, baseColor, alpha)
            }

            // Draw target block cells & numbered badges
            for ((idx, step) in res.steps.withIndex()) {
                val baseColor = stepColors[idx % stepColors.size]
                val isHighlighted = activeStepIndex == -1 || activeStepIndex == idx
                drawStepCells(canvas, step, boardRect, cellW, cellH, baseColor, isHighlighted)
                drawTrayBadge(canvas, step, scaleX, scaleY, baseColor, isHighlighted)
            }

            canvas.restore()
        }

        // Draw compact status pill near top-center
        val banner = statusBanner
        if (!banner.isNullOrBlank()) {
            val textW = bannerTextPaint.measureText(banner)
            val padX = 40f
            val padY = 20f
            val cx = width / 2f
            val topY = height * 0.085f
            val rect = RectF(cx - textW / 2f - padX, topY, cx + textW / 2f + padX, topY + 56f + padY)
            canvas.drawRoundRect(rect, 36f, 36f, bannerBgPaint)
            canvas.drawText(banner, cx, rect.centerY() + 13f, bannerTextPaint)
        }
    }

    private fun drawStepCells(
        canvas: Canvas,
        step: MoveStep,
        boardRect: RectF,
        cellW: Float,
        cellH: Float,
        baseColor: Int,
        highlighted: Boolean
    ) {
        val fillAlpha = if (highlighted) 115 else 35
        val strokeAlpha = if (highlighted) 255 else 90

        fillPaint.color = Color.argb(fillAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        strokePaint.color = Color.argb(strokeAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        strokePaint.strokeWidth = if (highlighted) 6f else 3f

        val pad = cellW * 0.07f
        var sumX = 0f
        var sumY = 0f

        for ((r, c) in step.placedCells) {
            val left = boardRect.left + c * cellW + pad
            val top = boardRect.top + r * cellH + pad
            val right = left + cellW - pad * 2f
            val bottom = top + cellH - pad * 2f
            val rect = RectF(left, top, right, bottom)
            canvas.drawRoundRect(rect, 10f, 10f, fillPaint)
            canvas.drawRoundRect(rect, 10f, 10f, strokePaint)
            sumX += rect.centerX()
            sumY += rect.centerY()
        }

        if (step.placedCells.isNotEmpty()) {
            val cx = sumX / step.placedCells.size
            val cy = sumY / step.placedCells.size
            val radius = cellW * 0.34f
            badgeBgPaint.color = Color.argb(if (highlighted) 245 else 110, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            canvas.drawCircle(cx, cy, radius, badgeBgPaint)

            badgeTextPaint.textSize = radius * 1.15f
            val label = step.orderNumber.toString()
            canvas.drawText(label, cx, cy + radius * 0.40f, badgeTextPaint)
        }
    }

    private fun drawTrayBadge(
        canvas: Canvas,
        step: MoveStep,
        scaleX: Float,
        scaleY: Float,
        baseColor: Int,
        highlighted: Boolean
    ) {
        val cx = step.piece.centerX * scaleX
        val cy = step.piece.centerY * scaleY
        val radius = 28f
        badgeBgPaint.color = Color.argb(if (highlighted) 240 else 100, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        canvas.drawCircle(cx, cy, radius, badgeBgPaint)
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = 3f
        canvas.drawCircle(cx, cy, radius, strokePaint)
        badgeTextPaint.textSize = 32f
        canvas.drawText(step.orderNumber.toString(), cx, cy + 11f, badgeTextPaint)
    }

    private fun drawStepArrow(
        canvas: Canvas,
        step: MoveStep,
        boardRect: RectF,
        cellW: Float,
        cellH: Float,
        scaleX: Float,
        scaleY: Float,
        baseColor: Int,
        alpha: Int
    ) {
        val startX = step.piece.centerX * scaleX
        val startY = step.piece.centerY * scaleY
        val targetCenterX = boardRect.left + (step.targetCol + step.piece.width / 2f) * cellW
        val targetCenterY = boardRect.top + (step.targetRow + step.piece.height / 2f) * cellH

        arrowPaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        arrowPaint.strokeWidth = 6f
        arrowPaint.pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)

        val midX = (startX + targetCenterX) / 2f
        val midY = (startY + targetCenterY) / 2f - 40f

        val path = Path().apply {
            moveTo(startX, startY)
            quadTo(midX, midY, targetCenterX, targetCenterY)
        }
        canvas.drawPath(path, arrowPaint)
        arrowPaint.pathEffect = null
    }
}
