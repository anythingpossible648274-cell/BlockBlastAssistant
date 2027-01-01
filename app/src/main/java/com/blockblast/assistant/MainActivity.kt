package com.blockblast.assistant

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.blockblast.assistant.core.AppPrefs
import com.blockblast.assistant.service.AutoDragAccessibilityService
import com.blockblast.assistant.service.FloatingOverlayService
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var btnToggleOverlay: Button
    private lateinit var tvLastError: TextView
    private lateinit var tvOverlayPermStatus: TextView
    private lateinit var tvAccessPermStatus: TextView
    private lateinit var btnGrantOverlay: Button
    private lateinit var btnGrantAccess: Button
    private lateinit var switchComboMode: Switch
    private lateinit var switchAutoLoop: Switch
    private lateinit var switchAutoAim: Switch
    private lateinit var switchGeminiFallback: Switch
    private lateinit var tvDragOffsetLabel: TextView
    private lateinit var seekDragOffset: SeekBar
    private lateinit var tvDragSpeedLabel: TextView
    private lateinit var seekDragSpeed: SeekBar
    private lateinit var etGeminiApiKey: EditText
    private lateinit var btnSaveGemini: Button
    private lateinit var btnResetDefaults: Button

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AppPrefs.setLastError(this, "")
            val svcIntent = Intent(this, FloatingOverlayService::class.java).apply {
                putExtra(FloatingOverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(FloatingOverlayService.EXTRA_RESULT_DATA, result.data)
            }
            try {
                ContextCompat.startForegroundService(this, svcIntent)
                Toast.makeText(this, "Starting floating helper…", Toast.LENGTH_SHORT).show()
            } catch (t: Throwable) {
                AppPrefs.setLastError(this, "Start failed: ${t.javaClass.simpleName}: ${t.message}")
                Toast.makeText(this, "Failed: ${t.message}", Toast.LENGTH_LONG).show()
            }
            btnToggleOverlay.postDelayed({ updateUiState() }, 450L)
        } else {
            Toast.makeText(this, "Screen capture permission is required", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnToggleOverlay = findViewById(R.id.btnToggleOverlay)
        tvLastError = findViewById(R.id.tvLastError)
        tvOverlayPermStatus = findViewById(R.id.tvOverlayPermStatus)
        tvAccessPermStatus = findViewById(R.id.tvAccessPermStatus)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        btnGrantAccess = findViewById(R.id.btnGrantAccess)
        switchComboMode = findViewById(R.id.switchComboMode)
        switchAutoLoop = findViewById(R.id.switchAutoLoop)
        switchAutoAim = findViewById(R.id.switchAutoAim)
        switchGeminiFallback = findViewById(R.id.switchGeminiFallback)
        tvDragOffsetLabel = findViewById(R.id.tvDragOffsetLabel)
        seekDragOffset = findViewById(R.id.seekDragOffset)
        tvDragSpeedLabel = findViewById(R.id.tvDragSpeedLabel)
        seekDragSpeed = findViewById(R.id.seekDragSpeed)
        etGeminiApiKey = findViewById(R.id.etGeminiApiKey)
        btnSaveGemini = findViewById(R.id.btnSaveGemini)
        btnResetDefaults = findViewById(R.id.btnResetDefaults)

        findViewById<android.view.View>(R.id.cardDevInfo).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.instagram.com/NaahNotMeDude/")))
            } catch (_: Exception) {
                Toast.makeText(this, "Instagram: @NaahNotMeDude", Toast.LENGTH_SHORT).show()
            }
        }

        maybeRequestNotificationPermission()
        loadPrefsIntoUi()
        wireListeners()
    }

    override fun onResume() {
        super.onResume()
        updateUiState()
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun loadPrefsIntoUi() {
        switchComboMode.isChecked = AppPrefs.isComboMode(this)
        switchAutoLoop.isChecked = AppPrefs.isAutoLoopEnabled(this)
        switchAutoAim.isChecked = AppPrefs.isAutoAimEnabled(this)
        switchGeminiFallback.isChecked = AppPrefs.isGeminiFallbackEnabled(this)
        etGeminiApiKey.setText(AppPrefs.getGeminiApiKey(this))

        val offsetCells = AppPrefs.getDragOffsetCells(this)
        seekDragOffset.progress = (offsetCells * 10f).toInt().coerceIn(0, 65)
        tvDragOffsetLabel.text = String.format(
            Locale.US,
            "Fine Lift Adjust: %.1f (keep default unless shifted)",
            offsetCells
        )

        val holdMs = AppPrefs.getDragHoldMs(this)
        seekDragSpeed.progress = ((holdMs - 200L) / 100L).toInt().coerceIn(0, 23)
        tvDragSpeedLabel.text = String.format(
            Locale.US,
            "Hold Before Drop: %.1f sec (dead-still, then drop)",
            holdMs / 1000f
        )
    }

    private fun wireListeners() {
        btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnGrantAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this,
                "Find 'BlockBlast Auto-Drag' and turn it ON",
                Toast.LENGTH_LONG
            ).show()
        }

        btnToggleOverlay.setOnClickListener {
            if (FloatingOverlayService.isRunning) {
                stopService(Intent(this, FloatingOverlayService::class.java))
                btnToggleOverlay.postDelayed({ updateUiState() }, 250L)
                return@setOnClickListener
            }

            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant 'Display Over Other Apps' first", Toast.LENGTH_SHORT).show()
                btnGrantOverlay.performClick()
                return@setOnClickListener
            }

            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }

        switchComboMode.setOnCheckedChangeListener { _, checked ->
            AppPrefs.setComboMode(this, checked)
        }

        switchAutoLoop.setOnCheckedChangeListener { _, checked ->
            AppPrefs.setAutoLoopEnabled(this, checked)
        }

        switchAutoAim.setOnCheckedChangeListener { _, checked ->
            AppPrefs.setAutoAimEnabled(this, checked)
        }

        switchGeminiFallback.setOnCheckedChangeListener { _, checked ->
            AppPrefs.setGeminiFallbackEnabled(this, checked)
        }

        seekDragOffset.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val cells = progress / 10f
                tvDragOffsetLabel.text = String.format(
                    Locale.US,
                    "Fine Lift Adjust: %.1f (keep default unless shifted)",
                    cells
                )
                if (fromUser) AppPrefs.setDragOffsetCells(this@MainActivity, cells)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekDragSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val ms = 200L + progress.toLong() * 100L
                tvDragSpeedLabel.text = String.format(
                    Locale.US,
                    "Hold Before Drop: %.1f sec (dead-still, then drop)",
                    ms / 1000f
                )
                if (fromUser) AppPrefs.setDragHoldMs(this@MainActivity, ms)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnResetDefaults.setOnClickListener {
            AppPrefs.resetDragDefaults(this)
            loadPrefsIntoUi()
            Toast.makeText(this, "Reset to exact 1.5× defaults", Toast.LENGTH_SHORT).show()
        }

        btnSaveGemini.setOnClickListener {
            val key = etGeminiApiKey.text.toString().trim()
            AppPrefs.setGeminiApiKey(this, key)
            Toast.makeText(
                this,
                if (key.isNotEmpty()) "Gemini API key saved" else "Gemini API key cleared",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun updateUiState() {
        val hasOverlay = Settings.canDrawOverlays(this)
        tvOverlayPermStatus.text = if (hasOverlay) "Granted" else "Not granted — required"
        tvOverlayPermStatus.setTextColor(
            ContextCompat.getColor(this, if (hasOverlay) R.color.accent_green else R.color.accent_amber)
        )
        btnGrantOverlay.text = if (hasOverlay) "OK" else "Grant"

        val isConnected = AutoDragAccessibilityService.isConnected()
        val isEnabledInSettings = AutoDragAccessibilityService.isEnabledInSettings(this)
        when {
            isConnected -> {
                tvAccessPermStatus.text = "Enabled (Auto-Drag ready)"
                tvAccessPermStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                btnGrantAccess.text = "On"
            }
            isEnabledInSettings -> {
                tvAccessPermStatus.text = "On in Settings — toggle Off & On to reconnect"
                tvAccessPermStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                btnGrantAccess.text = "Fix"
            }
            else -> {
                tvAccessPermStatus.text = "Off — needed only for Auto-Drag"
                tvAccessPermStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                btnGrantAccess.text = "Enable"
            }
        }

        val lastErr = AppPrefs.getLastError(this)
        if (lastErr.isNotBlank()) {
            tvLastError.text = "Last error: $lastErr"
            tvLastError.visibility = android.view.View.VISIBLE
        } else {
            tvLastError.visibility = android.view.View.GONE
        }

        if (FloatingOverlayService.isRunning) {
            btnToggleOverlay.text = "Stop Floating Assistant"
            btnToggleOverlay.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.accent_red)
        } else {
            btnToggleOverlay.text = "Start Floating Assistant"
            btnToggleOverlay.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.accent_green)
        }
    }
}
