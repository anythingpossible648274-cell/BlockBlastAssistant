package com.blockblast.assistant.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.blockblast.assistant.core.DetectedGame
import com.blockblast.assistant.core.MoveStep
import kotlin.math.abs

/**
 * AccessibilityService that performs smooth automated drags from each Block Blast
 * tray slot to its solver-recommended 8x8 board position.
 *
 * Block Blast applies a vertical finger-lift offset while dragging so the player
 * can see the block above their thumb. [dragOffsetCells] compensates for that lift.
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
        // Not needed — gestures are triggered explicitly from the floating overlay.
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
     * Executes [steps] sequentially with human-like smooth drag paths.
     */
    fun performSequence(
        game: DetectedGame,
        steps: List<MoveStep>,
        dragOffsetCells: Float,
        xDragScale: Float = 1.15f,
        dragDurationMs: Long,
        holdBeforeDropMs: Long = 1000L,
        delayBetweenMs: Long,
        screenWidth: Int,
        screenHeight: Int,
        onStepStarted: (Int) -> Unit,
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
        val safeXScale = xDragScale.coerceIn(0.8f, 1.6f)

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

            val startX = (step.piece.centerX * scaleX).coerceIn(10f, screenWidth - 10f)
            val startY = (step.piece.centerY * scaleY).coerceIn(10f, screenHeight - 10f)

            // Center of target piece on the board
            val targetPieceCenterX = boardLeft + (step.targetCol + step.piece.width / 2f) * cellW
            val targetPieceCenterY = boardTop + (step.targetRow + step.piece.height / 2f) * cellH

            // Block Blast amplifies horizontal drag delta (~1.15x) AND lifts the piece ~4.3 cells above finger.
            val compensatedFingerX = startX + (targetPieceCenterX - startX) / safeXScale
            val fingerEndX = compensatedFingerX.coerceIn(10f, screenWidth - 10f)
            val fingerEndY = (targetPieceCenterY + dragOffsetCells * cellH).coerceIn(10f, screenHeight - 10f)

            dispatchSmoothDrag(
                startX = startX,
                startY = startY,
                endX = fingerEndX,
                endY = fingerEndY,
                durationMs = dragDurationMs,
                holdBeforeDropMs = holdBeforeDropMs
            ) { success ->
                if (!success) {
                    busy = false
                    onComplete(false, "Gesture cancelled on step ${index + 1}")
                } else {
                    handler.postDelayed({ runNext(index + 1) }, delayBetweenMs)
                }
            }
        }

        runNext(0)
    }

    private fun dispatchSmoothDrag(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
        holdBeforeDropMs: Long,
        callback: (Boolean) -> Unit
    ) {
        val moveMs = durationMs.coerceIn(220L, 1200L)
        val holdMs = holdBeforeDropMs.coerceIn(200L, 2500L)

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            // Phase 1: Press and hold briefly so the game reliably picks up the tray piece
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
                        // Phase 2: Smooth straight drag to target finger position
                        val movePath = Path().apply {
                            moveTo(startX, startY + 1f)
                            lineTo(endX, endY)
                        }
                        val moveStroke = grabStroke.continueStroke(movePath, 0L, moveMs, true)
                        val moveGesture = GestureDescription.Builder().addStroke(moveStroke).build()
                        val okMove = dispatchGesture(
                            moveGesture,
                            object : GestureResultCallback() {
                                override fun onCompleted(gestureDescription: GestureDescription?) {
                                    // Phase 3: Hold still for ~1s so Block Blast snaps & settles before release
                                    val holdPath = Path().apply {
                                        moveTo(endX, endY)
                                        lineTo(endX, endY)
                                    }
                                    val holdStroke = moveStroke.continueStroke(holdPath, 0L, holdMs, false)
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

        // Fallback for Android 7.0/7.1
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, moveMs)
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
        if (!dispatched) {
            callback(false)
        }
    }

    companion object {
        @Volatile
        var instance: AutoDragAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun isEnabledInSettings(context: android.content.Context): Boolean {
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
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
