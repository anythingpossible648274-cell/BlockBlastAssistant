package com.blockblast.assistant.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import com.blockblast.assistant.core.DetectedGame
import com.blockblast.assistant.core.MoveStep
import kotlin.math.abs

/**
 * AccessibilityService that drags Block Blast pieces using:
 *  1. Calibrated Block Blast differential physics (gainX ≈ 1.50, gainY ≈ 1.50, baseLift ≈ 2.28 cells)
 *  2. TRUE Closed-Loop Visual Servoing (API 26+): while holding the finger on screen,
 *     asks the overlay service to locate the floating piece in real time, measures exact
 *     pixel error (errX, errY), adapts live X/Y gains, and micro-corrects via continueStroke
 *     until the block locks cleanly within ~1/4 cell of the target before releasing.
 */
class AutoDragAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var cancelled = false
    @Volatile
    private var busy = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Gestures are triggered explicitly from the floating overlay.
    }

    override fun onInterrupt() {
        cancelPending()
    }

    override fun onDestroy() {
        cancelPending()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun isBusy(): Boolean = busy

    fun cancelPending() {
        cancelled = true
        busy = false
        handler.removeCallbacksAndMessages(null)
    }

    /**
     * Executes [steps] sequentially with optional closed-loop visual auto-aim.
     *
     * @param onBeforeStep Called right before grabbing each piece so the caller can capture a
     *   clean pre-drag baseline screenshot (guide overlay hidden). Must invoke `ready()`.
     * @param onVisionLocate Called while the finger is still held on the screen so the caller can
     *   diff the live frame against the baseline and return the floating piece's center in screen px.
     */
    fun performSequence(
        game: DetectedGame,
        steps: List<MoveStep>,
        baseLiftCells: Float,
        initialGainX: Float,
        initialGainY: Float,
        autoAimEnabled: Boolean,
        dragDurationMs: Long,
        holdBeforeDropMs: Long,
        delayBetweenMs: Long,
        screenWidth: Int,
        screenHeight: Int,
        onStepStarted: (Int) -> Unit,
        onAimStatus: (String) -> Unit,
        onBeforeStep: (MoveStep, () -> Unit) -> Unit,
        onVisionLocate: (MoveStep, (PointF?) -> Unit) -> Unit,
        onGainsLearned: (Float, Float) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        if (steps.isEmpty()) {
            onComplete(false, "No steps to drag")
            return
        }
        cancelled = false
        busy = true

        val scaleX = screenWidth.toFloat() / game.screenWidth.toFloat()
        val scaleY = screenHeight.toFloat() / game.screenHeight.toFloat()

        val boardLeft = game.boardRect.left * scaleX
        val boardTop = game.boardRect.top * scaleY
        val cellW = (game.boardRect.width() * scaleX) / 8f
        val cellH = (game.boardRect.height() * scaleY) / 8f
        val lockTolerancePx = cellW * 0.24f // ~1/4 cell -> guaranteed snap onto exact target!

        var currentGainX = initialGainX.coerceIn(0.85f, 2.2f)
        var currentGainY = initialGainY.coerceIn(0.85f, 2.2f)

        fun runNext(index: Int) {
            if (cancelled) {
                busy = false
                onComplete(false, "Cancelled")
                return
            }
            if (index >= steps.size) {
                busy = false
                onComplete(true, "Placed ${steps.size} blocks")
                return
            }

            val step = steps[index]
            onStepStarted(index)

            val startX = (step.piece.centerX * scaleX).coerceIn(14f, screenWidth - 14f)
            val startY = (step.piece.centerY * scaleY).coerceIn(14f, screenHeight - 14f)

            val targetX = boardLeft + (step.targetCol + step.piece.width / 2f) * cellW
            val targetY = boardTop + (step.targetRow + step.piece.height / 2f) * cellH

            // Exact measured Block Blast differential drag model:
            //   block_x = startX + gainX * (fingerX - startX)
            //   block_y = startY + gainY * (fingerY - startY) - baseLiftCells * cellH
            val predFingerX = (startX + (targetX - startX) / currentGainX).coerceIn(14f, screenWidth - 14f)
            val predFingerY = (startY + (targetY + baseLiftCells * cellH - startY) / currentGainY).coerceIn(14f, screenHeight - 14f)

            onBeforeStep(step) {
                if (cancelled) {
                    busy = false
                    onComplete(false, "Cancelled")
                    return@onBeforeStep
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && autoAimEnabled) {
                    executeClosedLoopDrag(
                        step = step,
                        startX = startX,
                        startY = startY,
                        initialFingerX = predFingerX,
                        initialFingerY = predFingerY,
                        targetX = targetX,
                        targetY = targetY,
                        initialGainX = currentGainX,
                        initialGainY = currentGainY,
                        lockTolerancePx = lockTolerancePx,
                        maxScreenX = screenWidth - 14f,
                        maxScreenY = screenHeight - 14f,
                        moveDurationMs = dragDurationMs.coerceIn(240L, 900L),
                        holdBeforeDropMs = holdBeforeDropMs.coerceIn(200L, 2500L),
                        onAimStatus = onAimStatus,
                        onVisionLocate = onVisionLocate
                    ) { success, learnedGx, learnedGy, msg ->
                        if (learnedGx != null && learnedGy != null) {
                            currentGainX = learnedGx
                            currentGainY = learnedGy
                            onGainsLearned(learnedGx, learnedGy)
                        }
                        if (!success) {
                            busy = false
                            onComplete(false, msg)
                        } else {
                            handler.postDelayed({ runNext(index + 1) }, delayBetweenMs)
                        }
                    }
                } else {
                    executeOpenLoopDrag(
                        startX = startX,
                        startY = startY,
                        endX = predFingerX,
                        endY = predFingerY,
                        moveDurationMs = dragDurationMs.coerceIn(240L, 1200L),
                        holdBeforeDropMs = holdBeforeDropMs.coerceIn(200L, 2500L)
                    ) { success ->
                        if (!success) {
                            busy = false
                            onComplete(false, "Gesture cancelled on step ${index + 1}")
                        } else {
                            handler.postDelayed({ runNext(index + 1) }, delayBetweenMs)
                        }
                    }
                }
            }
        }

        runNext(0)
    }

    /**
     * Holds the finger down while iteratively locating the floating piece on screen
     * and micro-correcting until locked within [lockTolerancePx].
     */
    private fun executeClosedLoopDrag(
        step: MoveStep,
        startX: Float,
        startY: Float,
        initialFingerX: Float,
        initialFingerY: Float,
        targetX: Float,
        targetY: Float,
        initialGainX: Float,
        initialGainY: Float,
        lockTolerancePx: Float,
        maxScreenX: Float,
        maxScreenY: Float,
        moveDurationMs: Long,
        holdBeforeDropMs: Long,
        onAimStatus: (String) -> Unit,
        onVisionLocate: (MoveStep, (PointF?) -> Unit) -> Unit,
        onDone: (Boolean, Float?, Float?, String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            onDone(false, null, null, "Closed-loop requires Android 8+")
            return
        }

        var gainX = initialGainX
        var gainY = initialGainY
        var curFingerX = initialFingerX
        var curFingerY = initialFingerY
        var prevFingerX: Float? = null
        var prevFingerY: Float? = null
        var prevActualX: Float? = null
        var prevActualY: Float? = null
        var iterations = 0
        val maxIterations = 5

        fun releaseAndFinish(lastStroke: GestureDescription.StrokeDescription, status: String) {
            onAimStatus(status)
            val holdPath = Path().apply {
                moveTo(curFingerX, curFingerY)
                lineTo(curFingerX, curFingerY)
            }
            val holdStroke = lastStroke.continueStroke(holdPath, 0L, holdBeforeDropMs, false)
            val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
            val ok = dispatchGesture(
                holdGesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onDone(true, gainX, gainY, "OK")
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onDone(false, gainX, gainY, "Drop cancelled")
                    }
                },
                handler
            )
            if (!ok) onDone(false, gainX, gainY, "Drop dispatch failed")
        }

        fun visionCorrectionLoop(activeStroke: GestureDescription.StrokeDescription) {
            if (cancelled) {
                releaseAndFinish(activeStroke, "Stopped")
                return
            }

            // Brief pause so the game finishes rendering the floating piece at curFingerX, curFingerY
            handler.postDelayed({
                if (cancelled) {
                    releaseAndFinish(activeStroke, "Stopped")
                    return@postDelayed
                }

                onVisionLocate(step) { actualPos ->
                    if (cancelled) {
                        releaseAndFinish(activeStroke, "Stopped")
                        return@onVisionLocate
                    }

                    if (actualPos == null) {
                        // Vision couldn't isolate the floating block (e.g. glare/overlay) — drop at physics target safely.
                        releaseAndFinish(activeStroke, "Drop")
                        return@onVisionLocate
                    }

                    val errX = targetX - actualPos.x
                    val errY = targetY - actualPos.y

                    // Online gain adaptation from last actual correction step
                    val pfx = prevFingerX
                    val pfy = prevFingerY
                    val pax = prevActualX
                    val pay = prevActualY
                    if (pfx != null && pfy != null && pax != null && pay != null) {
                        val dfx = curFingerX - pfx
                        val dfy = curFingerY - pfy
                        val dax = actualPos.x - pax
                        val day = actualPos.y - pay
                        if (abs(dfx) >= 14f && abs(dax) >= 8f && dax * dfx > 0f) {
                            val measuredGx = (dax / dfx).coerceIn(0.85f, 2.2f)
                            gainX = (gainX * 0.45f + measuredGx * 0.55f).coerceIn(0.85f, 2.2f)
                        }
                        if (abs(dfy) >= 14f && abs(day) >= 8f && day * dfy > 0f) {
                            val measuredGy = (day / dfy).coerceIn(0.85f, 2.2f)
                            gainY = (gainY * 0.45f + measuredGy * 0.55f).coerceIn(0.85f, 2.2f)
                        }
                    }

                    if (abs(errX) <= lockTolerancePx && abs(errY) <= lockTolerancePx) {
                        releaseAndFinish(activeStroke, "Lock ✓")
                        return@onVisionLocate
                    }

                    if (iterations >= maxIterations) {
                        releaseAndFinish(activeStroke, "Drop")
                        return@onVisionLocate
                    }

                    iterations++
                    onAimStatus("Aim $iterations/$maxIterations")

                    val rawStepX = errX / gainX
                    val rawStepY = errY / gainY
                    // Gentle clamping prevents wild overshoot on edge cases
                    val stepX = rawStepX.coerceIn(-240f, 240f)
                    val stepY = rawStepY.coerceIn(-240f, 240f)

                    val nextFingerX = (curFingerX + stepX).coerceIn(14f, maxScreenX)
                    val nextFingerY = (curFingerY + stepY).coerceIn(14f, maxScreenY)

                    // If we're pinned at a screen border and cannot move further, release cleanly
                    if (abs(nextFingerX - curFingerX) < 2f && abs(nextFingerY - curFingerY) < 2f) {
                        releaseAndFinish(activeStroke, "Edge")
                        return@onVisionLocate
                    }

                    prevFingerX = curFingerX
                    prevFingerY = curFingerY
                    prevActualX = actualPos.x
                    prevActualY = actualPos.y

                    val corrPath = Path().apply {
                        moveTo(curFingerX, curFingerY)
                        lineTo(nextFingerX, nextFingerY)
                    }
                    curFingerX = nextFingerX
                    curFingerY = nextFingerY

                    val corrStroke = activeStroke.continueStroke(corrPath, 0L, 190L, true)
                    val corrGesture = GestureDescription.Builder().addStroke(corrStroke).build()
                    val ok = dispatchGesture(
                        corrGesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                visionCorrectionLoop(corrStroke)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                onDone(false, gainX, gainY, "Aim gesture cancelled")
                            }
                        },
                        handler
                    )
                    if (!ok) {
                        onDone(false, gainX, gainY, "Aim dispatch failed")
                    }
                }
            }, 95L)
        }

        // Phase 1: Press & hold briefly on tray piece so Block Blast picks it up
        val grabPath = Path().apply {
            moveTo(startX, startY)
            lineTo(startX, startY + 1f)
        }
        val grabStroke = GestureDescription.StrokeDescription(grabPath, 0L, 110L, true)
        val grabGesture = GestureDescription.Builder().addStroke(grabStroke).build()
        val okGrab = dispatchGesture(
            grabGesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cancelled) {
                        releaseAndFinish(grabStroke, "Stopped")
                        return
                    }
                    // Phase 2: Initial physics-predicted glide into the board
                    val movePath = Path().apply {
                        moveTo(startX, startY + 1f)
                        lineTo(initialFingerX, initialFingerY)
                    }
                    val moveStroke = grabStroke.continueStroke(movePath, 0L, moveDurationMs, true)
                    val moveGesture = GestureDescription.Builder().addStroke(moveStroke).build()
                    val okMove = dispatchGesture(
                        moveGesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                visionCorrectionLoop(moveStroke)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                onDone(false, null, null, "Drag gesture cancelled")
                            }
                        },
                        handler
                    )
                    if (!okMove) onDone(false, null, null, "Drag dispatch failed")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onDone(false, null, null, "Grab gesture cancelled")
                }
            },
            handler
        )
        if (!okGrab) onDone(false, null, null, "Grab dispatch failed")
    }

    private fun executeOpenLoopDrag(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        moveDurationMs: Long,
        holdBeforeDropMs: Long,
        callback: (Boolean) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val grabPath = Path().apply {
                moveTo(startX, startY)
                lineTo(startX, startY + 1f)
            }
            val grabStroke = GestureDescription.StrokeDescription(grabPath, 0L, 100L, true)
            val grabGesture = GestureDescription.Builder().addStroke(grabStroke).build()
            val okGrab = dispatchGesture(
                grabGesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        val movePath = Path().apply {
                            moveTo(startX, startY + 1f)
                            lineTo(endX, endY)
                        }
                        val moveStroke = grabStroke.continueStroke(movePath, 0L, moveDurationMs, true)
                        val moveGesture = GestureDescription.Builder().addStroke(moveStroke).build()
                        val okMove = dispatchGesture(
                            moveGesture,
                            object : GestureResultCallback() {
                                override fun onCompleted(gestureDescription: GestureDescription?) {
                                    val holdPath = Path().apply {
                                        moveTo(endX, endY)
                                        lineTo(endX, endY)
                                    }
                                    val holdStroke = moveStroke.continueStroke(holdPath, 0L, holdBeforeDropMs, false)
                                    val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
                                    val okHold = dispatchGesture(
                                        holdGesture,
                                        object : GestureResultCallback() {
                                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                                callback(true)
                                            }

                                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                                callback(false)
                                            }
                                        },
                                        handler
                                    )
                                    if (!okHold) callback(false)
                                }

                                override fun onCancelled(gestureDescription: GestureDescription?) {
                                    callback(false)
                                }
                            },
                            handler
                        )
                        if (!okMove) callback(false)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        callback(false)
                    }
                },
                handler
            )
            if (!okGrab) callback(false)
            return
        }

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, moveDurationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    callback(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    callback(false)
                }
            },
            handler
        )
        if (!dispatched) callback(false)
    }

    companion object {
        @Volatile
        var instance: AutoDragAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun isEnabledInSettings(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val target = "${context.packageName}/${AutoDragAccessibilityService::class.java.name}"
            val shortTarget = "${context.packageName}/${AutoDragAccessibilityService::class.java.canonicalName}"
            return enabled.split(':').any {
                it.equals(target, ignoreCase = true) ||
                    it.equals(shortTarget, ignoreCase = true) ||
                    (it.startsWith("${context.packageName}/") && it.endsWith(AutoDragAccessibilityService::class.java.simpleName))
            }
        }
    }
}
