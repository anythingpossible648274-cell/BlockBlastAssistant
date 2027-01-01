package com.blockblast.assistant.ai

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.util.Base64
import com.blockblast.assistant.core.DetectedGame
import com.blockblast.assistant.core.Piece
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional Gemini Vision fallback using the user's own Gemini API key.
 * Useful if the user switches to a custom Block Blast theme/skin where local color
 * detection isn't confident. Uses Gemini ONLY for reading the 8x8 board + 3 tray pieces,
 * then hands the exact state to [com.blockblast.assistant.core.BlockBlastSolver] for
 * mathematically optimal move calculation.
 */
object GeminiVisionFallback {

    fun analyzeWithGemini(
        bitmap: Bitmap,
        apiKey: String,
        model: String = "gemini-2.5-flash",
        fallbackBoardRect: RectF? = null
    ): DetectedGame? {
        if (apiKey.isBlank()) return null

        // Downscale to ~720px tall to keep upload fast and token usage cheap.
        val scale = minOf(1f, 720f / bitmap.height.toFloat())
        val scaledW = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val scaledH = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, scaledW, scaledH, true) else bitmap

        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        val base64Jpeg = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

        val prompt = """
            Analyze this Block Blast screenshot. Return ONLY valid JSON with no markdown fences:
            {
              "board": [8 strings, each exactly 8 chars using '#' for filled cell and '.' for empty cell],
              "boardRect": [left_frac, top_frac, right_frac, bottom_frac],
              "pieces": [
                {
                  "slot": 0 or 1 or 2,
                  "shape": [rows of '#' and '.'],
                  "center": [x_frac, y_frac]
                }
              ]
            }
            Include only non-empty tray pieces at the bottom. Fractions are 0.0 to 1.0 of image width/height.
        """.trimIndent()

        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", prompt))
                            .put(
                                JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", "image/jpeg")
                                        .put("data", base64Jpeg)
                                )
                            )
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.0)
                    .put("responseMimeType", "application/json")
            )
        }

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }

        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            val responseText = conn.inputStream.bufferedReader().use { it.readText() }
            parseGeminiResponse(responseText, bitmap.width, bitmap.height, fallbackBoardRect)
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun parseGeminiResponse(
        rawResponse: String,
        imgW: Int,
        imgH: Int,
        fallbackBoardRect: RectF?
    ): DetectedGame? {
        val root = JSONObject(rawResponse)
        val candidates = root.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val text = candidates.getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val json = JSONObject(text)
        val boardArr = json.optJSONArray("board") ?: return null
        if (boardArr.length() != 8) return null

        var boardMask = 0L
        for (r in 0 until 8) {
            val rowStr = boardArr.getString(r)
            if (rowStr.length < 8) return null
            for (c in 0 until 8) {
                if (rowStr[c] == '#') {
                    boardMask = boardMask or (1L shl (r * 8 + c))
                }
            }
        }

        val rectArr = json.optJSONArray("boardRect")
        val boardRect = if (rectArr != null && rectArr.length() == 4) {
            RectF(
                rectArr.getDouble(0).toFloat() * imgW,
                rectArr.getDouble(1).toFloat() * imgH,
                rectArr.getDouble(2).toFloat() * imgW,
                rectArr.getDouble(3).toFloat() * imgH
            )
        } else {
            fallbackBoardRect ?: RectF(imgW * 0.056f, imgH * 0.242f, imgW * 0.941f, imgH * 0.640f)
        }

        val piecesArr = json.optJSONArray("pieces") ?: JSONArray()
        val pieces = mutableListOf<Piece>()
        val palette = intArrayOf(
            Color.rgb(168, 118, 255),
            Color.rgb(255, 162, 74),
            Color.rgb(74, 210, 255)
        )
        val estCell = (boardRect.width() / 8f) * 0.47f

        for (i in 0 until piecesArr.length()) {
            val pObj = piecesArr.getJSONObject(i)
            val slot = pObj.optInt("slot", i).coerceIn(0, 2)
            val shapeArr = pObj.optJSONArray("shape") ?: continue
            val cells = mutableListOf<Pair<Int, Int>>()
            var maxW = 0
            for (r in 0 until shapeArr.length()) {
                val rs = shapeArr.getString(r)
                maxW = maxOf(maxW, rs.length)
                for (c in rs.indices) {
                    if (rs[c] == '#') cells.add(r to c)
                }
            }
            if (cells.isEmpty()) continue
            val rMin = cells.minOf { it.first }
            val rMax = cells.maxOf { it.first }
            val cMin = cells.minOf { it.second }
            val cMax = cells.maxOf { it.second }
            val normCells = cells.map { (r, c) -> (r - rMin) to (c - cMin) }
            val normH = rMax - rMin + 1
            val normW = cMax - cMin + 1

            val centerArr = pObj.optJSONArray("center")
            val cx = if (centerArr != null && centerArr.length() == 2) {
                centerArr.getDouble(0).toFloat() * imgW
            } else {
                imgW * when (slot) { 0 -> 0.212f; 1 -> 0.503f; else -> 0.794f }
            }
            val cy = if (centerArr != null && centerArr.length() == 2) {
                centerArr.getDouble(1).toFloat() * imgH
            } else {
                imgH * 0.760f
            }

            val halfW = normW * estCell / 2f
            val halfH = normH * estCell / 2f
            pieces.add(
                Piece(
                    slotIndex = slot,
                    width = normW,
                    height = normH,
                    cells = normCells,
                    screenRect = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH),
                    argbColor = palette[slot % palette.size]
                )
            )
        }

        return DetectedGame(
            boardMask = boardMask,
            boardRect = boardRect,
            pieces = pieces,
            isAnimating = false,
            screenWidth = imgW,
            screenHeight = imgH,
            source = "gemini"
        )
    }
}
