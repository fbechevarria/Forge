package com.forge.creator5.slicer

import java.io.File
import java.util.Locale
import kotlin.math.ceil

data class ModelStabilityWarning(
    val title: String,
    val message: String,
    val isHighRisk: Boolean
)

data class SlicedGcodeAnalysis(
    val fileSizeBytes: Long,
    val layerCount: Int,
    val linearMoveCount: Int,
    val arcMoveCount: Int,
    val estimatedExpandedSegments: Long,
    val skipHeavy3dPreview: Boolean,
    val warningMessage: String?
)

/**
 * Analyzes loaded 3D models and sliced G-code files for mobile memory/GPU complexity
 * so large or arc-heavy prints warn the user cleanly instead of crashing the 3D preview.
 */
object ModelComplexityAnalyzer {

    fun analyzeModel(
        parts: List<MeshPart>,
        transform: PartTransform,
        printProfile: PrintProfile
    ): ModelStabilityWarning? {
        val printable = parts.filterNot { it.isNegativePart }
        if (printable.isEmpty()) return null

        val totalTriangles = printable.sumOf { it.triangleCount.toLong() }.coerceAtLeast(0L)
        val combined = BoundingBox(
            minX = printable.minOf { it.bounds.minX },
            minY = printable.minOf { it.bounds.minY },
            minZ = printable.minOf { it.bounds.minZ },
            maxX = printable.maxOf { it.bounds.maxX },
            maxY = printable.maxOf { it.bounds.maxY },
            maxZ = printable.maxOf { it.bounds.maxZ }
        )
        val rotBounds = StlUtils.computeRotatedBounds(combined, transform)
        val layerHeight = printProfile.layerHeight.coerceAtLeast(0.05)
        val estimatedLayers = ceil((rotBounds.sizeZ / layerHeight).toDouble()).toInt().coerceAtLeast(1)
        val footprintAreaMm2 = rotBounds.sizeX * rotBounds.sizeY
        val layerAreaScore = estimatedLayers.toFloat() * footprintAreaMm2

        val isHighRisk = estimatedLayers >= 350 ||
            totalTriangles >= 400_000L ||
            layerAreaScore >= 4_500_000f
        val isModerateRisk = estimatedLayers >= 220 ||
            totalTriangles >= 200_000L ||
            layerAreaScore >= 2_500_000f

        if (!isHighRisk && !isModerateRisk) return null

        val dims = "${"%.0f".format(Locale.US, rotBounds.sizeX)}×" +
            "${"%.0f".format(Locale.US, rotBounds.sizeY)}×" +
            "${"%.0f".format(Locale.US, rotBounds.sizeZ)} mm"
        val layerStr = "~$estimatedLayers layers at ${"%.2f".format(Locale.US, layerHeight)} mm"
        val triSuffix = if (totalTriangles >= 200_000L) ", ${totalTriangles / 1000}k tris" else ""
        val hint = if (layerHeight < 0.20) {
            " Consider Standard (0.20 mm) or Draft (0.28 mm) if preview becomes slow."
        } else {
            ""
        }

        return if (isHighRisk) {
            ModelStabilityWarning(
                title = "Heavy Model Warning",
                message = "Large print ($dims, $layerStr$triSuffix) — mobile slicing and 3D layer preview may be slow or unstable.$hint",
                isHighRisk = true
            )
        } else {
            ModelStabilityWarning(
                title = "Large Model Notice",
                message = "Detailed print ($dims, $layerStr$triSuffix) — 3D layer preview may use extra memory and feel slow on mobile.$hint",
                isHighRisk = false
            )
        }
    }

    fun analyzeSlicedGcode(gcodeFile: File, layerCount: Int): SlicedGcodeAnalysis {
        val fileSizeBytes = if (gcodeFile.exists()) gcodeFile.length() else 0L
        var linearCount = 0
        var arcCount = 0
        var curType = ""

        if (gcodeFile.exists()) {
            gcodeFile.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val trimmed = raw.trim()
                    if (trimmed.startsWith(";TYPE:")) {
                        curType = trimmed.substringAfter(";TYPE:").trim()
                        continue
                    }
                    if (curType == "Custom") continue
                    val code = trimmed.substringBefore(';')
                    val isLinear = code.startsWith("G1 ")
                    val isArc = code.startsWith("G2 ") || code.startsWith("G3 ")
                    if ((isLinear || isArc) && code.contains('E') && !code.contains("E-")) {
                        if (isArc) arcCount++ else linearCount++
                    }
                }
            }
        }

        val estimatedExpandedSegments = linearCount.toLong() + arcCount.toLong() * 4L
        return fromCounts(
            fileSizeBytes = fileSizeBytes,
            layerCount = layerCount,
            linearCount = linearCount,
            arcCount = arcCount,
            estimatedExpandedSegments = estimatedExpandedSegments
        )
    }

    fun fromCounts(
        fileSizeBytes: Long,
        layerCount: Int,
        linearCount: Int,
        arcCount: Int,
        estimatedExpandedSegments: Long = linearCount.toLong() + arcCount.toLong() * 4L
    ): SlicedGcodeAnalysis {
        val mb = fileSizeBytes / (1024.0 * 1024.0)
        // GLES 3.0 instanced VBOs handle millions of segments (~24B/segment); only skip truly extreme prints
        val skipHeavy3dPreview = estimatedExpandedSegments > 3_000_000L || fileSizeBytes > 60L * 1024L * 1024L
        val warningMessage = when {
            skipHeavy3dPreview -> {
                val arcPart = if (arcCount >= 1_000) ", ${arcCount / 1000}k arcs" else ""
                "Extreme G-code (${"%.1f".format(Locale.US, mb)} MB, $layerCount layers$arcPart) — 3D layer preview was skipped to prevent crashes. Your full-quality G-code is ready to Print or Save."
            }
            estimatedExpandedSegments > 250_000L || fileSizeBytes > 8L * 1024L * 1024L || layerCount >= 250 -> {
                "Large G-code (${"%.1f".format(Locale.US, mb)} MB, $layerCount layers) — 3D layer preview may be slow on mobile, though your sliced G-code is full quality."
            }
            else -> null
        }

        return SlicedGcodeAnalysis(
            fileSizeBytes = fileSizeBytes,
            layerCount = layerCount,
            linearMoveCount = linearCount,
            arcMoveCount = arcCount,
            estimatedExpandedSegments = estimatedExpandedSegments,
            skipHeavy3dPreview = skipHeavy3dPreview,
            warningMessage = warningMessage
        )
    }
}
