package com.blockblast.assistant.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.blockblast.assistant.MainActivity
import com.blockblast.assistant.R
import com.blockblast.assistant.ai.GeminiVisionFallback
import com.blockblast.assistant.core.AppPrefs
import com.blockblast.assistant.core.BlockBlastSolver
import com.blockblast.assistant.core.DetectedGame
import com.blockblast.assistant.core.ScreenAnalyzer
import com.blockblast.assistant.core.SolveResult
import com.blockblast.assistant.overlay.GuideOverlayView
import java.util.concurrent.Executors

/**
 * Foreground service hosting:
 *  - MediaProjection screen capture (Android 14+ compliant startForeground ordering)
 *  - Draggable floating action pill (Solve / Auto / Clear / Close)
 *  - Click-through [GuideOverlayView] rendering the 1 -> 2 -> 3 optimal moves
 */
class FloatingOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var guideOverlay: GuideOverlayView? = null
    private var floatingView: View? = null
    private var floatingParams: WindowManager.LayoutParams? = null
    private var statusText: TextView? = null
    private var btnSolve: TextView? = null
    private var btnAuto: TextView? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = 420

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var lastGame: DetectedGame? = null
    private var lastResult: SolveResult? = null
    @Volatile
    private var autoLoopRunning = false
    private var overlaysAdded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        updateScreenMetrics()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        // Android 14+ requires a valid MediaProjection token BEFORE startForeground(mediaProjection).
        if (resultCode != Activity.RESULT_OK || data == null) {
            if (!isRunning) {
                reportError("Missing screen capture permission data. Please start from the app.")
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            reportError("Display Over Other Apps permission is not granted.")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgsType)
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed", t)
            reportError("Could not start foreground service: ${t.javaClass.simpleName}: ${t.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            if (!overlaysAdded) {
                setupOverlays()
                overlaysAdded = true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "setupOverlays failed", t)
            reportError("Could not show floating button: ${t.javaClass.simpleName}: ${t.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            if (mediaProjection == null) {
                initMediaProjection(resultCode, data)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "initMediaProjection failed", t)
            reportError("Could not start screen capture: ${t.javaClass.simpleName}: ${t.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        AppPrefs.setLastError(this, "")
        isRunning = true
        return START_NOT_STICKY
    }

    private fun updateScreenMetrics() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenDensity = metrics.densityDpi

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenWidth = bounds.width().coerceAtLeast(1)
            screenHeight = bounds.height().coerceAtLeast(1)
        } else {
            screenWidth = metrics.widthPixels.coerceAtLeast(1)
            screenHeight = metrics.heightPixels.coerceAtLeast(1)
        }
    }

    private fun initMediaProjection(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection returned null")
        mediaProjection = projection

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    toast("Screen capture stopped")
                    stopSelf()
                }
            }
        }, mainHandler)

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "BlockBlastCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )
        statusText?.text = "Ready"
    }

    private fun setupOverlays() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Fullscreen click-through guide overlay
        val guide = GuideOverlayView(this)
        val guideParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(guide, guideParams)
        guideOverlay = guide

        // Inflate floating bar using a themed wrapper so styles resolve cleanly on all OEM ROMs
        val themedCtx = ContextThemeWrapper(this, R.style.Theme_BlockBlastAssistant)
        val bar = LayoutInflater.from(themedCtx).inflate(R.layout.overlay_floating_bar, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = (screenHeight * 0.14f).toInt()
        }

        statusText = bar.findViewById(R.id.tvOverlayStatus)
        btnSolve = bar.findViewById(R.id.btnOverlaySolve)
        btnAuto = bar.findViewById(R.id.btnOverlayAuto)
        val btnClear = bar.findViewById<ImageButton>(R.id.btnOverlayClear)
        val btnClose = bar.findViewById<ImageButton>(R.id.btnOverlayClose)
        val dragHandle = bar.findViewById<View>(R.id.overlayDragHandle)

        btnSolve?.setOnClickListener {
            captureAndSolve(autoPlayAfter = false)
        }

        btnAuto?.setOnClickListener {
            if (autoLoopRunning || AutoDragAccessibilityService.instance?.isBusy() == true) {
                autoLoopRunning = false
                AutoDragAccessibilityService.instance?.cancelPending()
                statusText?.text = "Stopped"
                btnAuto?.text = "Auto"
                return@setOnClickListener
            }

            if (!AutoDragAccessibilityService.isConnected()) {
                toast("Enable Auto-Drag Accessibility Service in the app first")
                statusText?.text = "No Access."
                return@setOnClickListener
            }

            autoLoopRunning = AppPrefs.isAutoLoopEnabled(this)
            val game = lastGame
            val res = lastResult
            if (game != null && res != null && res.steps.isNotEmpty()) {
                runAutoDrag(game, res)
            } else {
                captureAndSolve(autoPlayAfter = true)
            }
        }

        btnClear.setOnClickListener {
            lastGame = null
            lastResult = null
            guideOverlay?.clear()
            statusText?.text = "Ready"
        }

        btnClose.setOnClickListener {
            stopSelf()
        }

        enableDragging(dragHandle)
        windowManager.addView(bar, params)
        floatingView = bar
        floatingParams = params
    }

    private fun enableDragging(handle: View) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f

        handle.setOnTouchListener { _, event ->
            val params = floatingParams ?: return@setOnTouchListener false
            val bar = floatingView ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - touchX).toInt()
                    params.y = initY + (event.rawY - touchY).toInt()
                    try {
                        windowManager.updateViewLayout(bar, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                else -> false
            }
        }
    }

    private var dragBaselineBitmap: Bitmap? = null
    private val barLoc = IntArray(2)

    private fun clearBaseline() {
        val old = dragBaselineBitmap
        dragBaselineBitmap = null
        if (old != null && !old.isRecycled) {
            try {
                old.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun captureBarScreenRect(): android.graphics.RectF? {
        val bar = floatingView ?: return null
        if (bar.visibility != View.VISIBLE) return null
        bar.getLocationOnScreen(barLoc)
        return android.graphics.RectF(
            barLoc[0].toFloat(),
            barLoc[1].toFloat(),
            (barLoc[0] + bar.width).toFloat(),
            (barLoc[1] + bar.height).toFloat()
        )
    }

    private fun captureAndSolve(autoPlayAfter: Boolean, retryForMissingPiece: Boolean = true) {
        if (mediaProjection == null || imageReader == null) {
            toast("Screen capture not ready. Re-launch from app.")
            return
        }

        statusText?.text = "Thinking…"
        guideOverlay?.visibility = View.INVISIBLE
        floatingView?.visibility = View.INVISIBLE

        mainHandler.postDelayed({
            val bitmap = grabLatestBitmap()
            floatingView?.visibility = View.VISIBLE
            guideOverlay?.visibility = View.VISIBLE
            guideOverlay?.showMessage("Thinking… reading all 3 blocks")

            if (bitmap == null) {
                statusText?.text = "Retry"
                guideOverlay?.showMessage("Could not grab frame — tap Solve again")
                return@postDelayed
            }

            val solveStartMs = android.os.SystemClock.elapsedRealtime()
            worker.execute {
                try {
                    var detected = ScreenAnalyzer.analyze(bitmap)
                    val apiKey = AppPrefs.getGeminiApiKey(this)
                    val useGeminiFallback = AppPrefs.isGeminiFallbackEnabled(this) && apiKey.isNotBlank()

                    if ((detected == null || (detected.pieces.isEmpty() && !detected.isAnimating)) && useGeminiFallback) {
                        mainHandler.post { statusText?.text = "Gemini…" }
                        val geminiDetected = GeminiVisionFallback.analyzeWithGemini(
                            bitmap = bitmap,
                            apiKey = apiKey,
                            model = AppPrefs.getGeminiModel(this),
                            fallbackBoardRect = detected?.boardRect
                        )
                        if (geminiDetected != null) {
                            detected = geminiDetected
                        }
                    }

                    if (detected == null) {
                        mainHandler.post {
                            statusText?.text = "No board"
                            guideOverlay?.showMessage("Board not detected — open Block Blast")
                            autoLoopRunning = false
                        }
                        return@execute
                    }

                    if (detected.isAnimating) {
                        mainHandler.post {
                            statusText?.text = "Wait…"
                            guideOverlay?.showMessage("Line-clear animation active — retry in 1s")
                            if (autoPlayAfter && autoLoopRunning) {
                                mainHandler.postDelayed({ captureAndSolve(autoPlayAfter = true) }, 900L)
                            }
                        }
                        return@execute
                    }

                    // If we saw fewer than 3 pieces and haven't double-checked yet, wait briefly for slide-in animation to settle
                    if (retryForMissingPiece && detected.pieces.size in 1..2 && detected.source == "local_cv") {
                        mainHandler.postDelayed({
                            captureAndSolve(autoPlayAfter = autoPlayAfter, retryForMissingPiece = false)
                        }, 240L)
                        return@execute
                    }

                    if (detected.pieces.isEmpty()) {
                        mainHandler.post {
                            statusText?.text = "No pieces"
                            guideOverlay?.showMessage("No tray pieces detected")
                            autoLoopRunning = false
                        }
                        return@execute
                    }

                    val comboMode = AppPrefs.isComboMode(this)
                    val solveResult = BlockBlastSolver.solve(detected.boardMask, detected.pieces, comboMode)
                    val finalDetected = detected

                    // Ensure at least ~650ms deliberate think window so all 3 blocks are read & shown cleanly
                    val elapsed = android.os.SystemClock.elapsedRealtime() - solveStartMs
                    val remainingThinkMs = (650L - elapsed).coerceAtLeast(0L)

                    mainHandler.postDelayed({
                        lastGame = finalDetected
                        lastResult = solveResult
                        guideOverlay?.showSolution(finalDetected, solveResult)
                        statusText?.text = if (solveResult.totalLinesCleared > 0) {
                            "+${solveResult.totalLinesCleared}L"
                        } else {
                            "${solveResult.solveTimeMs}ms"
                        }

                        if (autoPlayAfter && solveResult.steps.isNotEmpty()) {
                            runAutoDrag(finalDetected, solveResult)
                        } else if (solveResult.steps.isEmpty()) {
                            autoLoopRunning = false
                            btnAuto?.text = "Auto"
                        }
                    }, remainingThinkMs)
                } catch (t: Throwable) {
                    Log.e(TAG, "captureAndSolve error", t)
                    mainHandler.post {
                        statusText?.text = "Error"
                        guideOverlay?.showMessage("Analysis failed: ${t.javaClass.simpleName}")
                        autoLoopRunning = false
                        btnAuto?.text = "Auto"
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }, 120L)
    }

    private fun runAutoDrag(game: DetectedGame, result: SolveResult) {
        val svc = AutoDragAccessibilityService.instance
        if (svc == null) {
            toast("Accessibility Service disconnected")
            autoLoopRunning = false
            btnAuto?.text = "Auto"
            return
        }

        btnAuto?.text = "Stop"
        statusText?.text = "Aiming…"
        val baseLiftCells = AppPrefs.getDragOffsetCells(this)
        val gainX = AppPrefs.getDragXScale(this)
        val gainY = AppPrefs.getDragYScale(this)
        val autoAim = AppPrefs.isAutoAimEnabled(this)
        val durationMs = AppPrefs.getDragDurationMs(this)
        val holdMs = AppPrefs.getDragHoldMs(this)
        val delayMs = AppPrefs.getAutoDragDelayMs(this)

        svc.performSequence(
            game = game,
            steps = result.steps,
            baseLiftCells = baseLiftCells,
            initialGainX = gainX,
            initialGainY = gainY,
            autoAimEnabled = autoAim,
            dragDurationMs = durationMs,
            holdBeforeDropMs = holdMs,
            delayBetweenMs = delayMs,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            onStepStarted = { idx ->
                mainHandler.post {
                    guideOverlay?.setActiveStep(idx)
                    statusText?.text = "Move ${idx + 1}/${result.steps.size}"
                }
            },
            onAimStatus = { label ->
                mainHandler.post {
                    statusText?.text = label
                }
            },
            onBeforeStep = { _, ready ->
                // Hide guide overlay temporarily and grab a clean baseline of the board BEFORE touching the piece
                mainHandler.post {
                    guideOverlay?.visibility = View.INVISIBLE
                    mainHandler.postDelayed({
                        clearBaseline()
                        dragBaselineBitmap = grabLatestBitmap()
                        ready()
                    }, 60L)
                }
            },
            onVisionLocate = { step, callback ->
                // Keep guideOverlay hidden during auto-drag diff so ONLY the moving Block Blast piece shows up
                val baseline = dragBaselineBitmap
                if (baseline == null || baseline.isRecycled) {
                    mainHandler.post { callback(null) }
                    return@performSequence
                }
                val barRect = captureBarScreenRect()
                val live = grabLatestBitmap()
                if (live == null) {
                    mainHandler.post { callback(null) }
                    return@performSequence
                }
                val scaleX = screenWidth.toFloat() / game.screenWidth.toFloat()
                val scaleY = screenHeight.toFloat() / game.screenHeight.toFloat()
                val scaledTrayRect = android.graphics.RectF(
                    step.piece.screenRect.left * scaleX,
                    step.piece.screenRect.top * scaleY,
                    step.piece.screenRect.right * scaleX,
                    step.piece.screenRect.bottom * scaleY
                )
                val scaledCellW = game.cellWidth * scaleX
                worker.execute {
                    val found = try {
                        ScreenAnalyzer.detectFloatingPiece(
                            baseline = baseline,
                            current = live,
                            pieceColor = step.piece.argbColor,
                            sourceTrayRect = scaledTrayRect,
                            ignoreBarRect = barRect,
                            boardCellW = scaledCellW,
                            pieceWidthCells = step.piece.width,
                            pieceHeightCells = step.piece.height
                        )
                    } catch (_: Throwable) {
                        null
                    } finally {
                        live.recycle()
                    }
                    mainHandler.post { callback(found) }
                }
            },
            onGainsLearned = { gx, gy ->
                AppPrefs.setDragXScale(this, gx)
                AppPrefs.setDragYScale(this, gy)
            },
            onComplete = { ok, msg ->
                worker.execute { clearBaseline() }
                mainHandler.post {
                    guideOverlay?.visibility = View.VISIBLE
                    guideOverlay?.clear()
                    lastGame = null
                    lastResult = null
                    if (ok && autoLoopRunning && AppPrefs.isAutoLoopEnabled(this)) {
                        statusText?.text = "Next…"
                        mainHandler.postDelayed({
                            if (autoLoopRunning) captureAndSolve(autoPlayAfter = true)
                        }, 1100L)
                    } else {
                        btnAuto?.text = "Auto"
                        statusText?.text = if (ok) "Done" else "Stopped"
                        if (!ok) toast(msg)
                    }
                }
            }
        )
    }

    private fun grabLatestBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * screenWidth

            val raw = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride,
                screenHeight,
                Bitmap.Config.ARGB_8888
            )
            raw.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) {
                raw
            } else {
                val cropped = Bitmap.createBitmap(raw, 0, 0, screenWidth, screenHeight)
                raw.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Block Blast AI Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, FloatingOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle("Block Blast AI Helper")
            .setContentText("Floating solver overlay is active")
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun reportError(msg: String) {
        AppPrefs.setLastError(this, msg)
        mainHandler.post {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        autoLoopRunning = false
        isRunning = false
        clearBaseline()
        AutoDragAccessibilityService.instance?.cancelPending()
        worker.shutdownNow()
        floatingView?.let { v ->
            try {
                windowManager.removeView(v)
            } catch (_: Exception) {
            }
        }
        guideOverlay?.let { v ->
            try {
                windowManager.removeView(v)
            } catch (_: Exception) {
            }
        }
        floatingView = null
        guideOverlay = null
        overlaysAdded = false
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FloatingOverlayService"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val ACTION_STOP = "com.blockblast.assistant.STOP"
        private const val CHANNEL_ID = "blockblast_overlay_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
