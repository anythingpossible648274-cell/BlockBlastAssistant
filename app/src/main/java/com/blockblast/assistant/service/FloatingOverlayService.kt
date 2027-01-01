package com.blockblast.assistant.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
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
 *  - MediaProjection screen capture
 *  - Draggable floating action pill (Solve / Auto / Clear / Close)
 *  - Click-through [GuideOverlayView] rendering the 1 -> 2 -> 3 optimal moves
 */
class FloatingOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var guideOverlay: GuideOverlayView
    private lateinit var floatingView: View
    private lateinit var floatingParams: WindowManager.LayoutParams
    private lateinit var statusText: TextView
    private lateinit var btnSolve: Button
    private lateinit var btnAuto: Button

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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        setupOverlays()
        isRunning = true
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

        if (resultCode == Activity.RESULT_OK && data != null && mediaProjection == null) {
            initMediaProjection(resultCode, data)
        }

        return START_STICKY
    }

    private fun initMediaProjection(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data)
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
        statusText.text = "Ready"
    }

    private fun setupOverlays() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Fullscreen click-through guide overlay
        guideOverlay = GuideOverlayView(this)
        val guideParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(guideOverlay, guideParams)

        // Draggable floating control pill
        floatingView = LayoutInflater.from(this).inflate(R.layout.overlay_floating_bar, null)
        floatingParams = WindowManager.LayoutParams(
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

        statusText = floatingView.findViewById(R.id.tvOverlayStatus)
        btnSolve = floatingView.findViewById(R.id.btnOverlaySolve)
        btnAuto = floatingView.findViewById(R.id.btnOverlayAuto)
        val btnClear = floatingView.findViewById<ImageButton>(R.id.btnOverlayClear)
        val btnClose = floatingView.findViewById<ImageButton>(R.id.btnOverlayClose)
        val dragHandle = floatingView.findViewById<View>(R.id.overlayDragHandle)

        btnSolve.setOnClickListener {
            captureAndSolve(autoPlayAfter = false)
        }

        btnAuto.setOnClickListener {
            if (autoLoopRunning || AutoDragAccessibilityService.instance?.isBusy() == true) {
                autoLoopRunning = false
                AutoDragAccessibilityService.instance?.cancelPending()
                statusText.text = "Stopped"
                btnAuto.text = "Auto"
                return@setOnClickListener
            }

            if (!AutoDragAccessibilityService.isConnected()) {
                toast("Enable Auto-Drag Accessibility Service in the app first")
                statusText.text = "No Access."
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
            guideOverlay.clear()
            statusText.text = "Ready"
        }

        btnClose.setOnClickListener {
            stopSelf()
        }

        enableDragging(dragHandle)
        windowManager.addView(floatingView, floatingParams)
    }

    private fun enableDragging(handle: View) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f

        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = floatingParams.x
                    initY = floatingParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    floatingParams.x = initX + (event.rawX - touchX).toInt()
                    floatingParams.y = initY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(floatingView, floatingParams)
                    true
                }
                else -> false
            }
        }
    }

    private fun captureAndSolve(autoPlayAfter: Boolean) {
        if (mediaProjection == null || imageReader == null) {
            toast("Screen capture not ready. Re-launch from app.")
            return
        }

        statusText.text = "Scanning…"
        // Temporarily hide overlay & floating bar so they don't pollute the screenshot
        guideOverlay.visibility = View.INVISIBLE
        floatingView.visibility = View.INVISIBLE

        mainHandler.postDelayed({
            val bitmap = grabLatestBitmap()
            floatingView.visibility = View.VISIBLE
            guideOverlay.visibility = View.VISIBLE

            if (bitmap == null) {
                statusText.text = "Retry"
                guideOverlay.showMessage("Could not grab frame — tap Solve again")
                return@postDelayed
            }

            worker.execute {
                var detected = ScreenAnalyzer.analyze(bitmap)
                val apiKey = AppPrefs.getGeminiApiKey(this)
                val useGeminiFallback = AppPrefs.isGeminiFallbackEnabled(this) && apiKey.isNotBlank()

                // Fallback to Gemini Vision if local CV couldn't find board/pieces cleanly
                if ((detected == null || (detected.pieces.isEmpty() && !detected.isAnimating)) && useGeminiFallback) {
                    mainHandler.post { statusText.text = "Gemini…" }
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

                bitmap.recycle()

                if (detected == null) {
                    mainHandler.post {
                        statusText.text = "No board"
                        guideOverlay.showMessage("Board not detected — open Block Blast")
                        autoLoopRunning = false
                    }
                    return@execute
                }

                if (detected.isAnimating) {
                    mainHandler.post {
                        statusText.text = "Wait…"
                        guideOverlay.showMessage("Line-clear animation active — retry in 1s")
                        if (autoPlayAfter && autoLoopRunning) {
                            mainHandler.postDelayed({ captureAndSolve(autoPlayAfter = true) }, 900L)
                        }
                    }
                    return@execute
                }

                if (detected.pieces.isEmpty()) {
                    mainHandler.post {
                        statusText.text = "No pieces"
                        guideOverlay.showMessage("No tray pieces detected")
                        autoLoopRunning = false
                    }
                    return@execute
                }

                val comboMode = AppPrefs.isComboMode(this)
                val solveResult = BlockBlastSolver.solve(detected.boardMask, detected.pieces, comboMode)

                mainHandler.post {
                    lastGame = detected
                    lastResult = solveResult
                    guideOverlay.showSolution(detected, solveResult)
                    statusText.text = if (solveResult.totalLinesCleared > 0) {
                        "+${solveResult.totalLinesCleared}L"
                    } else {
                        "${solveResult.solveTimeMs}ms"
                    }

                    if (autoPlayAfter && solveResult.steps.isNotEmpty()) {
                        runAutoDrag(detected, solveResult)
                    } else if (solveResult.steps.isEmpty()) {
                        autoLoopRunning = false
                        btnAuto.text = "Auto"
                    }
                }
            }
        }, 90L)
    }

    private fun runAutoDrag(game: DetectedGame, result: SolveResult) {
        val svc = AutoDragAccessibilityService.instance
        if (svc == null) {
            toast("Accessibility Service disconnected")
            autoLoopRunning = false
            btnAuto.text = "Auto"
            return
        }

        btnAuto.text = "Stop"
        statusText.text = "Dragging…"
        val offsetCells = AppPrefs.getDragOffsetCells(this)
        val durationMs = AppPrefs.getDragDurationMs(this)
        val delayMs = AppPrefs.getAutoDragDelayMs(this)

        svc.performSequence(
            game = game,
            steps = result.steps,
            dragOffsetCells = offsetCells,
            dragDurationMs = durationMs,
            delayBetweenMs = delayMs,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            onStepStarted = { idx ->
                mainHandler.post {
                    guideOverlay.setActiveStep(idx)
                    statusText.text = "Move ${idx + 1}/${result.steps.size}"
                }
            },
            onComplete = { ok, msg ->
                mainHandler.post {
                    guideOverlay.clear()
                    lastGame = null
                    lastResult = null
                    if (ok && autoLoopRunning && AppPrefs.isAutoLoopEnabled(this)) {
                        statusText.text = "Next…"
                        mainHandler.postDelayed({
                            if (autoLoopRunning) captureAndSolve(autoPlayAfter = true)
                        }, 1100L)
                    } else {
                        btnAuto.text = "Auto"
                        statusText.text = if (ok) "Done" else "Stopped"
                        if (!ok) toast(msg)
                    }
                }
            }
        )
    }

    private fun grabLatestBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = reader.acquireLatestImage() ?: return null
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

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        autoLoopRunning = false
        AutoDragAccessibilityService.instance?.cancelPending()
        worker.shutdownNow()
        try {
            windowManager.removeView(floatingView)
        } catch (_: Exception) {
        }
        try {
            windowManager.removeView(guideOverlay)
        } catch (_: Exception) {
        }
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        isRunning = false
        super.onDestroy()
    }

    companion object {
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
