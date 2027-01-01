package com.blockblast.assistant.core

import android.content.Context
import android.graphics.RectF

/**
 * Represents a single polyomino piece in one of the 3 tray slots.
 * [mask] is stored row-major in the lowest [height] bytes of an Int (or simply [cells]).
 */
data class Piece(
    val slotIndex: Int,
    val width: Int,
    val height: Int,
    /** Normalized occupied (row, col) coordinates relative to top-left of the piece. */
    val cells: List<Pair<Int, Int>>,
    /** Pixel bounds of this piece in the captured screen bitmap. */
    val screenRect: RectF,
    /** Average RGB color of the piece for drawing matching guide overlays. */
    val argbColor: Int
) {
    val cellCount: Int get() = cells.size
    val centerX: Float get() = screenRect.centerX()
    val centerY: Float get() = screenRect.centerY()

    fun signature(): String {
        val grid = Array(height) { CharArray(width) { '.' } }
        for ((r, c) in cells) {
            if (r in 0 until height && c in 0 until width) {
                grid[r][c] = '#'
            }
        }
        return grid.joinToString("/") { String(it) }
    }
}

/**
 * Result of analyzing a Block Blast screenshot.
 */
data class DetectedGame(
    /** 64-bit bitboard: bit (r * 8 + c) == 1 if cell (r, c) is occupied. */
    val boardMask: Long,
    /** Detected inner 8x8 grid rect in screen pixels. */
    val boardRect: RectF,
    /** Detected tray pieces (up to 3, skipping empty slots). */
    val pieces: List<Piece>,
    /** True if a line-clear animation/glow was detected across the board. */
    val isAnimating: Boolean = false,
    /** Screen dimensions of the analyzed bitmap. */
    val screenWidth: Int,
    val screenHeight: Int,
    /** Source of detection ("local_cv" or "gemini"). */
    val source: String = "local_cv"
) {
    val cellWidth: Float get() = boardRect.width() / 8f
    val cellHeight: Float get() = boardRect.height() / 8f

    fun isCellFilled(row: Int, col: Int): Boolean {
        val bit = 1L shl (row * 8 + col)
        return (boardMask and bit) != 0L
    }
}

/**
 * One recommended placement in sequence (step 1, 2, or 3).
 */
data class MoveStep(
    val orderNumber: Int, // 1, 2, or 3
    val piece: Piece,
    /** Top-left row/col on the 8x8 grid where the piece's bounding box goes. */
    val targetRow: Int,
    val targetCol: Int,
    /** Number of full rows + columns cleared immediately by placing this piece. */
    val linesCleared: Int,
    /** Board bitboard AFTER placing this piece and clearing lines. */
    val boardAfter: Long,
    /** Exact cell coordinates (row, col) occupied by this piece on the board. */
    val placedCells: List<Pair<Int, Int>>
)

/**
 * Full solution for the current hand of pieces.
 */
data class SolveResult(
    val steps: List<MoveStep>,
    val totalLinesCleared: Int,
    val clearedInRound: Boolean,
    val scoreEstimate: Float,
    val fitAllPieces: Boolean,
    val boardAfterAll: Long,
    val solveTimeMs: Long,
    val nodesEvaluated: Int
) {
    val summary: String
        get() {
            if (steps.isEmpty()) return "No legal moves found"
            val parts = mutableListOf<String>()
            parts.add(if (fitAllPieces) "${steps.size}/${steps.size} fit" else "${steps.size} fit")
            if (totalLinesCleared > 0) parts.add("+$totalLinesCleared line${if (totalLinesCleared > 1) "s" else ""}")
            parts.add("${solveTimeMs}ms")
            return parts.joinToString(" • ")
        }
}

/**
 * Persistent user settings stored in SharedPreferences.
 */
object AppPrefs {
    private const val PREF_NAME = "blockblast_assistant_prefs"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_GEMINI_FALLBACK = "gemini_fallback_enabled"
    private const val KEY_GEMINI_MODEL = "gemini_model"
    private const val KEY_AUTO_AIM = "auto_aim_enabled_v4"
    private const val KEY_DRAG_OFFSET_CELLS = "drag_offset_cells_v4"
    private const val KEY_DRAG_X_SCALE = "drag_x_scale_v4"
    private const val KEY_DRAG_Y_SCALE = "drag_y_scale_v4"
    private const val KEY_DRAG_DURATION_MS = "drag_duration_ms_v4"
    private const val KEY_DRAG_HOLD_MS = "drag_hold_ms_v4"
    private const val KEY_AUTO_DRAG_DELAY_MS = "auto_drag_delay_ms"
    private const val KEY_COMBO_MODE = "combo_mode"
    private const val KEY_AUTO_LOOP = "auto_loop_enabled"

    fun getGeminiApiKey(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_API_KEY, "") ?: ""

    fun setGeminiApiKey(ctx: Context, key: String) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_GEMINI_API_KEY, key.trim()).apply()
    }

    fun isGeminiFallbackEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_GEMINI_FALLBACK, true)

    fun setGeminiFallbackEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_GEMINI_FALLBACK, enabled).apply()
    }

    fun getGeminiModel(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_MODEL, "gemini-2.5-flash") ?: "gemini-2.5-flash"

    fun setGeminiModel(ctx: Context, model: String) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_GEMINI_MODEL, model.trim().ifEmpty { "gemini-2.5-flash" }).apply()
    }

    /**
     * False (default) = rock-solid exact 1.50x physics drag with zero jitter/oscillation.
     * True = experimental closed-loop visual micro-adjust (may wobble on glowing snap previews).
     */
    fun isAutoAimEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_AIM, false)

    fun setAutoAimEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_AIM, enabled).apply()
    }

    /**
     * Vertical base lift offset (in board-cell units) when dragging a piece from the tray.
     * Measured exact Block Blast physics: block_dy = 1.50 * finger_dy - 2.28 * cellH.
     */
    fun getDragOffsetCells(ctx: Context): Float =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_DRAG_OFFSET_CELLS, 2.28f)

    fun setDragOffsetCells(ctx: Context, cells: Float) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_DRAG_OFFSET_CELLS, cells.coerceIn(0f, 6.5f)).apply()
    }

    /** Horizontal drag sensitivity multiplier (exact 1.50x in Block Blast). */
    fun getDragXScale(ctx: Context): Float =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_DRAG_X_SCALE, 1.50f)

    fun setDragXScale(ctx: Context, scale: Float) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_DRAG_X_SCALE, scale.coerceIn(0.85f, 2.2f)).apply()
    }

    /** Vertical drag sensitivity multiplier (exact 1.50x in Block Blast). */
    fun getDragYScale(ctx: Context): Float =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_DRAG_Y_SCALE, 1.50f)

    fun setDragYScale(ctx: Context, scale: Float) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_DRAG_Y_SCALE, scale.coerceIn(0.85f, 2.2f)).apply()
    }

    fun getDragDurationMs(ctx: Context): Long =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_DRAG_DURATION_MS, 450L)

    fun setDragDurationMs(ctx: Context, ms: Long) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putLong(KEY_DRAG_DURATION_MS, ms.coerceIn(220L, 1200L)).apply()
    }

    /** Dead-still hold time at target before releasing finger (verified best: 200ms = 0.2s). */
    fun getDragHoldMs(ctx: Context): Long =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_DRAG_HOLD_MS, 200L)

    fun setDragHoldMs(ctx: Context, ms: Long) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putLong(KEY_DRAG_HOLD_MS, ms.coerceIn(200L, 2500L)).apply()
    }

    fun resetDragDefaults(ctx: Context) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_AIM, false)
            .putBoolean(KEY_COMBO_MODE, true)
            .putBoolean(KEY_AUTO_LOOP, true)
            .putFloat(KEY_DRAG_OFFSET_CELLS, 2.28f)
            .putFloat(KEY_DRAG_X_SCALE, 1.50f)
            .putFloat(KEY_DRAG_Y_SCALE, 1.50f)
            .putLong(KEY_DRAG_DURATION_MS, 450L)
            .putLong(KEY_DRAG_HOLD_MS, 200L)
            .apply()
    }

    fun getAutoDragDelayMs(ctx: Context): Long =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_AUTO_DRAG_DELAY_MS, 550L)

    fun setAutoDragDelayMs(ctx: Context, ms: Long) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putLong(KEY_AUTO_DRAG_DELAY_MS, ms.coerceIn(250L, 2000L)).apply()
    }

    /** True = prioritize keeping the combo streak alive; False = pure survival/space. */
    fun isComboMode(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_COMBO_MODE, true)

    fun setComboMode(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_COMBO_MODE, enabled).apply()
    }

    fun isAutoLoopEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_LOOP, true)

    fun setAutoLoopEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_LOOP, enabled).apply()
    }

    private const val KEY_LAST_ERROR = "last_service_error"

    fun getLastError(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_ERROR, "") ?: ""

    fun setLastError(ctx: Context, error: String) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_ERROR, error).apply()
    }
}
