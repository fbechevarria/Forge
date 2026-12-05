package com.forge.creator5.slicer

import java.io.File
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Lightweight 3D toolpath representation extracted from a sliced .gcode file,
 * ready for GPU 3D bead rendering with a layer scrubber.
 */
data class GcodeLayerSegments(
    val layerIndex: Int,
    val zHeight: Float,
    /** Interleaved [x1, y1, z1, x2, y2, z2, ...] per toolhead 0..N-1 */
    val segmentsByTool: Map<Int, FloatArray>,
    val layerHeight: Float = 0.20f,
    /** Interleaved [x1, y1, z1, x2, y2, z2, ...] non-extrusion travel & Z-hop moves */
    val travelSegments: FloatArray = FloatArray(0),
    /** Interleaved [x1, y1, z1, x2, y2, z2, ...] extrusion and travel moves in execution order */
    val orderedMoves: FloatArray = FloatArray(0),
    /** One entry per move in [orderedMoves]: toolhead index (>= 0) or -1 for travel */
    val orderedMoveMeta: IntArray = IntArray(0)
) {
    val moveCount: Int get() = orderedMoveMeta.size

    /**
     * Returns `[x, y, z, toolheadFloat]` for the nozzle tip at [moveLimit] (clamped to `0..moveCount`),
     * or `null` when no ordered moves were captured.
     */
    fun nozzleTipAt(moveLimit: Int): FloatArray? {
        if (moveCount == 0 || orderedMoves.size < 6) return null
        if (moveLimit <= 0) {
            val firstTool = (0 until moveCount).firstOrNull { orderedMoveMeta[it] >= 0 }
                ?.let { orderedMoveMeta[it] } ?: 0
            return floatArrayOf(orderedMoves[0], orderedMoves[1], orderedMoves[2], firstTool.toFloat())
        }
        val lastIdx = (moveLimit - 1).coerceIn(0, moveCount - 1)
        val base = lastIdx * 6
        var activeTool = 0
        for (i in lastIdx downTo 0) {
            val meta = orderedMoveMeta[i]
            if (meta >= 0) {
                activeTool = meta
                break
            }
        }
        return floatArrayOf(
            orderedMoves[base + 3],
            orderedMoves[base + 4],
            orderedMoves[base + 5],
            activeTool.toFloat()
        )
    }
}

data class GcodePreviewData(
    val layers: List<GcodeLayerSegments>,
    val totalSegments: Int,
    val totalTravelSegments: Int = 0
)

object GcodePreviewParser {

    /**
     * Parses a .gcode file (supporting M82/M83 extrusion and G0/G1/G2/G3 moves)
     * into per-layer, per-toolhead 3D extrusion line segments plus non-extrusion
     * travel moves and ordered toolhead playback paths.
     *
     * Preserves 100% of perimeter/wall moves and decimates only infill/travel if a file
     * is very large so mobile OpenGL stays crisp and smooth.
     */
    fun parse(gcodeFile: File, maxTotalSegments: Int = 140_000): GcodePreviewData {
        var wallLinearMoves = 0
        var wallArcMoves = 0
        var infillLinearMoves = 0
        var infillArcMoves = 0
        var travelMoves = 0
        var curType = ""
        var seenExtrusion = false
        var seenEndGcode = false
        gcodeFile.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val trimmed = raw.trim()
                if (trimmed.startsWith(";end_gcode")) {
                    seenEndGcode = true
                    continue
                }
                if (seenEndGcode) continue
                if (trimmed.startsWith(";TYPE:")) {
                    curType = trimmed.substringAfter(";TYPE:").trim()
                    continue
                }
                if (trimmed.startsWith("G0 ") || trimmed.startsWith("G1 ") ||
                    trimmed.startsWith("G2 ") || trimmed.startsWith("G3 ")
                ) {
                    val code = trimmed.substringBefore(';').trim()
                    if (code.contains('E') && curType != "Custom" && !code.contains("E-")) {
                        seenExtrusion = true
                        val isArcMove = code.startsWith("G2 ") || code.startsWith("G3 ")
                        if (isWallOrFeaturePriority(curType)) {
                            if (isArcMove) wallArcMoves++ else wallLinearMoves++
                        } else {
                            if (isArcMove) infillArcMoves++ else infillLinearMoves++
                        }
                    } else if (seenExtrusion && curType != "Custom" &&
                        (code.contains('X') || code.contains('Y') || code.contains('Z'))
                    ) {
                        travelMoves++
                    }
                }
            }
        }
        val totalArcMoves = wallArcMoves + infillArcMoves
        val arcStepMm: Double
        val minArcSteps: Int
        val maxArcSteps: Int
        val estSegsPerArc: Int
        when {
            totalArcMoves <= 2_000 -> {
                arcStepMm = 0.45
                minArcSteps = 2
                maxArcSteps = 48
                estSegsPerArc = 1
            }
            totalArcMoves <= 25_000 -> {
                arcStepMm = 1.0
                minArcSteps = 2
                maxArcSteps = 16
                estSegsPerArc = 3
            }
            else -> {
                arcStepMm = 2.0
                minArcSteps = 1
                maxArcSteps = 4
                estSegsPerArc = 2
            }
        }
        val safeMax = maxTotalSegments.coerceAtLeast(1)
        val estWallSegs = wallLinearMoves + wallArcMoves * estSegsPerArc
        val estInfillSegs = infillLinearMoves + infillArcMoves * estSegsPerArc
        val wallStride = if (estWallSegs > safeMax) {
            ((estWallSegs + safeMax - 1) / safeMax).coerceAtLeast(1)
        } else {
            1
        }
        val infillBudget = (safeMax - estWallSegs / wallStride).coerceAtLeast(safeMax / 6)
        val infillStride = if (estInfillSegs > infillBudget) {
            ((estInfillSegs + infillBudget - 1) / infillBudget).coerceAtLeast(1)
        } else {
            1
        }
        val maxTravelSegments = maxOf(12_000, safeMax / 4)
        val travelStride = if (travelMoves > maxTravelSegments) {
            ((travelMoves + maxTravelSegments - 1) / maxTravelSegments).coerceAtLeast(1)
        } else {
            1
        }
        val hardCap = if (maxTotalSegments >= 10_000) maxTotalSegments * 2 else Int.MAX_VALUE

        var relativeExtrusion = false
        var currentTool = 0
        var curX = 0f
        var curY = 0f
        var curZ = 0f
        var curE = 0f
        var currentFeatureType = ""
        var hasStartedExtruding = false
        var inEndGcode = false

        var currentLayerZ = 0f
        var pendingLayerZ: Float? = null
        val layerBuilders = mutableListOf<LayerBuilder>()

        fun ensureLayer(z: Float): LayerBuilder {
            if (layerBuilders.isEmpty()) {
                layerBuilders.add(LayerBuilder(z = z, hasZFromExtrusion = true))
            }
            return layerBuilders.last()
        }

        var wallCounter = 0
        var infillCounter = 0
        var travelCounter = 0
        var keptSegments = 0
        var keptTravelSegments = 0

        fun recordMove(layer: LayerBuilder, tool: Int, x1: Float, y1: Float, z1: Float, x2: Float, y2: Float, z2: Float) {
            layer.tools.getOrPut(tool) { FloatList() }.add6(x1, y1, z1, x2, y2, z2)
            layer.orderedMoves.add6(x1, y1, z1, x2, y2, z2)
            layer.orderedMeta.add(tool)
            keptSegments++
        }

        gcodeFile.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.substringBefore(';').trim()
                if (line.isEmpty()) {
                    val trimmedRaw = raw.trim()
                    when {
                        trimmedRaw.startsWith(";end_gcode") -> {
                            inEndGcode = true
                        }
                        trimmedRaw.startsWith(";TYPE:") -> {
                            currentFeatureType = trimmedRaw.substringAfter(";TYPE:").trim()
                        }
                        trimmedRaw.startsWith(";LAYER:") || trimmedRaw.startsWith(";LAYER_CHANGE") -> {
                            if (layerBuilders.isNotEmpty() && layerBuilders.last().hasSegments()) {
                                layerBuilders.add(
                                    LayerBuilder(
                                        z = pendingLayerZ ?: curZ,
                                        hasZFromExtrusion = false
                                    )
                                )
                            }
                            pendingLayerZ = null
                        }
                        trimmedRaw.startsWith(";Z:") -> {
                            trimmedRaw.substringAfter(";Z:").trim().toFloatOrNull()?.let { parsedZ ->
                                pendingLayerZ = parsedZ
                                if (layerBuilders.isNotEmpty() && !layerBuilders.last().hasSegments()) {
                                    layerBuilders.last().z = parsedZ
                                }
                            }
                        }
                    }
                    continue
                }

                when {
                    line == "M82" -> relativeExtrusion = false
                    line == "M83" -> relativeExtrusion = true
                    line.startsWith("T") && line.length >= 2 && line[1].isDigit() -> {
                        val t = line.substring(1).takeWhile { it.isDigit() }.toIntOrNull()
                        if (t != null && t >= 0) currentTool = t
                    }
                    line.startsWith("G92") -> {
                        parseAxis(line, 'E')?.let { curE = it }
                    }
                    line.startsWith("G0 ") || line.startsWith("G1 ") ||
                        line.startsWith("G2 ") || line.startsWith("G3 ") -> {
                        val isArc = line.startsWith("G2 ") || line.startsWith("G3 ")
                        val isCw = line.startsWith("G2 ")
                        val nx = parseAxis(line, 'X') ?: curX
                        val ny = parseAxis(line, 'Y') ?: curY
                        val nz = parseAxis(line, 'Z') ?: curZ
                        val ne = parseAxis(line, 'E')

                        val isExtruding = if (ne != null) {
                            if (relativeExtrusion) ne > 0.0001f else ne > curE + 0.0001f
                        } else {
                            false
                        }

                        val movedOrArc = isArc || nx != curX || ny != curY
                        if (isExtruding && movedOrArc && currentFeatureType != "Custom" && !inEndGcode) {
                            hasStartedExtruding = true
                            if (nz > currentLayerZ + 0.04f && layerBuilders.isNotEmpty() &&
                                layerBuilders.last().hasSegments()
                            ) {
                                currentLayerZ = nz
                                layerBuilders.add(LayerBuilder(z = nz, hasZFromExtrusion = true))
                            } else if (layerBuilders.isEmpty()) {
                                currentLayerZ = nz
                            }

                            val layer = ensureLayer(nz)
                            if (!layer.hasZFromExtrusion) {
                                layer.z = nz
                                layer.hasZFromExtrusion = true
                                currentLayerZ = nz
                            }

                            val isWall = isWallOrFeaturePriority(currentFeatureType)
                            val overHardCap = keptSegments >= hardCap
                            val keep = if (isWall) {
                                (wallCounter++ % wallStride) == 0
                            } else {
                                !overHardCap && (infillCounter++ % infillStride) == 0
                            }

                            if (keep) {
                                if (!isArc) {
                                    recordMove(layer, currentTool, curX, curY, nz, nx, ny, nz)
                                } else {
                                    val iOff = parseAxis(line, 'I') ?: 0f
                                    val jOff = parseAxis(line, 'J') ?: 0f
                                    val cx = curX + iOff
                                    val cy = curY + jOff
                                    val r = hypot((curX - cx).toDouble(), (curY - cy).toDouble())
                                    if (r > 1e-4 && !overHardCap) {
                                        val startA = atan2((curY - cy).toDouble(), (curX - cx).toDouble())
                                        val endA = atan2((ny - cy).toDouble(), (nx - cx).toDouble())
                                        var sweep = endA - startA
                                        if (isCw) {
                                            if (sweep >= -1e-6) sweep -= 2.0 * PI
                                        } else {
                                            if (sweep <= 1e-6) sweep += 2.0 * PI
                                        }
                                        val arcLen = kotlin.math.abs(sweep) * r
                                        val steps = ceil(arcLen / arcStepMm).toInt().coerceIn(minArcSteps, maxArcSteps)
                                        var px = curX
                                        var py = curY
                                        for (s in 1..steps) {
                                            val frac = s.toDouble() / steps.toDouble()
                                            val ang = startA + sweep * frac
                                            val sx = if (s == steps) nx else (cx + r * cos(ang)).toFloat()
                                            val sy = if (s == steps) ny else (cy + r * sin(ang)).toFloat()
                                            recordMove(layer, currentTool, px, py, nz, sx, sy, nz)
                                            px = sx
                                            py = sy
                                        }
                                    } else {
                                        recordMove(layer, currentTool, curX, curY, nz, nx, ny, nz)
                                    }
                                }
                            }
                        } else if (!isExtruding && !inEndGcode && hasStartedExtruding && currentFeatureType != "Custom") {
                            val dx = nx - curX
                            val dy = ny - curY
                            val dz = nz - curZ
                            if (dx * dx + dy * dy + dz * dz > 1e-6f && (travelCounter++ % travelStride) == 0) {
                                if (layerBuilders.isNotEmpty()) {
                                    val layer = layerBuilders.last()
                                    layer.travels.add6(curX, curY, curZ, nx, ny, nz)
                                    layer.orderedMoves.add6(curX, curY, curZ, nx, ny, nz)
                                    layer.orderedMeta.add(-1)
                                    keptTravelSegments++
                                }
                            }
                        }

                        curX = nx
                        curY = ny
                        curZ = nz
                        if (ne != null) {
                            curE = if (relativeExtrusion) curE + ne else ne
                        }
                    }
                }
            }
        }

        val layers = mutableListOf<GcodeLayerSegments>()
        var prevZ = 0f
        for (builder in layerBuilders) {
            val map = buildMap {
                for ((toolIdx, list) in builder.tools) {
                    if (list.size > 0) put(toolIdx, list.toFloatArray())
                }
            }
            if (map.isNotEmpty()) {
                val lh = (builder.z - prevZ).let { dz ->
                    if (dz in 0.06f..0.40f) dz else 0.20f
                }
                prevZ = builder.z
                layers.add(
                    GcodeLayerSegments(
                        layerIndex = layers.size,
                        zHeight = builder.z,
                        segmentsByTool = map,
                        layerHeight = lh,
                        travelSegments = builder.travels.toFloatArray(),
                        orderedMoves = builder.orderedMoves.toFloatArray(),
                        orderedMoveMeta = builder.orderedMeta.toIntArray()
                    )
                )
            }
        }

        return GcodePreviewData(
            layers = layers,
            totalSegments = keptSegments,
            totalTravelSegments = keptTravelSegments
        )
    }

    private fun isWallOrFeaturePriority(type: String): Boolean =
        type.isEmpty() ||
            type.contains("perimeter", ignoreCase = true) ||
            type.contains("wall", ignoreCase = true) ||
            type.contains("Top", ignoreCase = true) ||
            type.contains("Bottom", ignoreCase = true) ||
            type.contains("Wipe", ignoreCase = true) ||
            type.contains("Prime", ignoreCase = true)

    private class LayerBuilder(
        var z: Float,
        var hasZFromExtrusion: Boolean,
        val tools: MutableMap<Int, FloatList> = linkedMapOf(),
        val travels: FloatList = FloatList(),
        val orderedMoves: FloatList = FloatList(),
        val orderedMeta: IntList = IntList()
    ) {
        fun hasSegments(): Boolean = tools.values.any { it.size > 0 }
    }

    private fun parseAxis(line: String, axis: Char): Float? {
        var idx = line.indexOf(axis)
        while (idx != -1) {
            val prevOk = idx == 0 || line[idx - 1] == ' '
            if (prevOk) {
                val start = idx + 1
                var end = start
                while (end < line.length && (line[end].isDigit() || line[end] == '.' || line[end] == '-')) {
                    end++
                }
                if (end > start) {
                    return line.substring(start, end).toFloatOrNull()
                }
            }
            idx = line.indexOf(axis, idx + 1)
        }
        return null
    }

    private class FloatList(initialCapacity: Int = 256) {
        private var data = FloatArray(initialCapacity)
        var size = 0
            private set

        fun add6(a: Float, b: Float, c: Float, d: Float, e: Float, f: Float) {
            if (size + 6 > data.size) {
                data = data.copyOf(maxOf(data.size * 2, size + 6))
            }
            data[size++] = a; data[size++] = b; data[size++] = c
            data[size++] = d; data[size++] = e; data[size++] = f
        }

        fun toFloatArray(): FloatArray = data.copyOf(size)
    }

    private class IntList(initialCapacity: Int = 128) {
        private var data = IntArray(initialCapacity)
        var size = 0
            private set

        fun add(v: Int) {
            if (size >= data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = v
        }

        fun toIntArray(): IntArray = data.copyOf(size)
    }
}
