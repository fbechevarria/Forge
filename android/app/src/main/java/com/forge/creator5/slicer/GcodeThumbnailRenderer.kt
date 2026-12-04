package com.forge.creator5.slicer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.File
import java.io.FileOutputStream
import kotlin.math.cos
import kotlin.math.sin

/**
 * Renders a compact 3/4 isometric PNG preview thumbnail from parsed sliced G-code toolpaths.
 */
object GcodeThumbnailRenderer {

    fun renderThumbnail(
        preview: GcodePreviewData?,
        toolColorsHex: Map<Int, String>,
        outFile: File,
        sizePx: Int = 240
    ): Boolean {
        if (preview == null || preview.layers.isEmpty()) return false

        val layers = preview.layers
        val layerStride = maxOf(1, layers.size / 70)

        val az = Math.toRadians(35.0)
        val el = Math.toRadians(32.0)
        val cosA = cos(az).toFloat()
        val sinA = sin(az).toFloat()
        val cosE = cos(el).toFloat()
        val sinE = sin(el).toFloat()

        fun projU(x: Float, y: Float): Float = x * cosA - y * sinA
        fun projV(x: Float, y: Float, z: Float): Float {
            val depth = x * sinA + y * cosA
            return z * cosE - depth * sinE
        }

        var minU = Float.POSITIVE_INFINITY
        var maxU = Float.NEGATIVE_INFINITY
        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY

        for (li in layers.indices step layerStride) {
            val layer = layers[li]
            for (arr in layer.segmentsByTool.values) {
                val segCount = arr.size / 6
                val segStride = maxOf(1, segCount / 400)
                var i = 0
                while (i < segCount) {
                    val base = i * 6
                    for (k in 0..1) {
                        val o = base + k * 3
                        val u = projU(arr[o], arr[o + 1])
                        val v = projV(arr[o], arr[o + 1], arr[o + 2])
                        if (u < minU) minU = u
                        if (u > maxU) maxU = u
                        if (v < minV) minV = v
                        if (v > maxV) maxV = v
                    }
                    i += segStride
                }
            }
        }

        if (!minU.isFinite() || !minV.isFinite()) return false
        val spanU = (maxU - minU).coerceAtLeast(1f)
        val spanV = (maxV - minV).coerceAtLeast(1f)
        val pad = sizePx * 0.12f
        val scale = (sizePx - 2f * pad) / maxOf(spanU, spanV)
        val midU = (minU + maxU) / 2f
        val midV = (minV + maxV) / 2f
        val half = sizePx / 2f

        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(13, 17, 23))

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 1.6f
        }

        val parsedTools = mutableMapOf<Int, Int>()
        fun colorForTool(tool: Int, brightness: Float): Int {
            val base = parsedTools.getOrPut(tool) { parseToolRgb(toolColorsHex[tool], tool) }
            val r = (Color.red(base).coerceAtLeast(48) * brightness).toInt().coerceIn(0, 255)
            val g = (Color.green(base).coerceAtLeast(48) * brightness).toInt().coerceIn(0, 255)
            val b = (Color.blue(base).coerceAtLeast(52) * brightness).toInt().coerceIn(0, 255)
            return Color.rgb(r, g, b)
        }

        val maxLayerIdx = (layers.size - 1).coerceAtLeast(1)
        for (li in layers.indices step layerStride) {
            val layer = layers[li]
            val brightness = 0.68f + 0.32f * (li.toFloat() / maxLayerIdx.toFloat())
            for ((tool, arr) in layer.segmentsByTool) {
                paint.color = colorForTool(tool, brightness)
                val segCount = arr.size / 6
                val segStride = maxOf(1, segCount / 500)
                var i = 0
                while (i < segCount) {
                    val base = i * 6
                    val sx1 = half + (projU(arr[base], arr[base + 1]) - midU) * scale
                    val sy1 = half - (projV(arr[base], arr[base + 1], arr[base + 2]) - midV) * scale
                    val sx2 = half + (projU(arr[base + 3], arr[base + 4]) - midU) * scale
                    val sy2 = half - (projV(arr[base + 3], arr[base + 4], arr[base + 5]) - midV) * scale
                    canvas.drawLine(sx1, sy1, sx2, sy2, paint)
                    i += segStride
                }
            }
        }

        return runCatching {
            outFile.parentFile?.mkdirs()
            FileOutputStream(outFile).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 92, out)
            }
            bmp.recycle()
            outFile.exists() && outFile.length() > 0L
        }.getOrElse {
            bmp.recycle()
            false
        }
    }

    private fun parseToolRgb(hex: String?, index: Int): Int {
        if (!hex.isNullOrBlank()) {
            val parsed = runCatching {
                val clean = hex.trim().removePrefix("#").take(6)
                Color.parseColor("#$clean")
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return when (index % 4) {
            0 -> Color.rgb(255, 255, 255)
            1 -> Color.rgb(56, 189, 248)
            2 -> Color.rgb(255, 107, 53)
            else -> Color.rgb(70, 70, 75)
        }
    }
}
