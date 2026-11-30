package com.forge.creator5.slicer

import java.io.File

/**
 * Lightweight 3D toolpath representation extracted from a sliced .gcode file,
 * ready for GPU GL_LINES rendering with a layer scrubber.
 */
data class GcodeLayerSegments(
    val layerIndex: Int,
    val zHeight: Float,
    /** Interleaved [x1, y1, z1, x2, y2, z2, ...] per toolhead 0..3 */
    val segmentsByTool: Map<Int, FloatArray>
)

data class GcodePreviewData(
    val layers: List<GcodeLayerSegments>,
    val totalSegments: Int
)

object GcodePreviewParser {

    /**
     * Parses a .gcode file (supporting both M82 absolute and M83 relative extrusion)
     * into per-layer, per-toolhead 3D extrusion line segments.
     *
     * Automatically samples segments if a file is very large so mobile OpenGL stays 60fps.
     */
    fun parse(gcodeFile: File, maxTotalSegments: Int = 180_000): GcodePreviewData {
        // Quick pass to estimate extrusion lines for stride decimation on giant files
        var approxG1 = 0
        gcodeFile.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.startsWith("G1 ") && line.contains('E')) approxG1++
            }
        }
        val stride = maxOf(1, approxG1 / maxTotalSegments)

        var relativeExtrusion = false
        var currentTool = 0
        var curX = 0f
        var curY = 0f
        var curZ = 0f
        var curE = 0f

        var currentLayerIdx = 0
        var currentLayerZ = 0f
        val layerBuilders = mutableListOf<Pair<Float, Array<FloatList>>>()

        fun ensureLayer(z: Float): Array<FloatList> {
            if (layerBuilders.isEmpty()) {
                layerBuilders.add(z to Array(4) { FloatList() })
            }
            return layerBuilders.last().second
        }

        var g1Counter = 0
        var keptSegments = 0

        gcodeFile.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.substringBefore(';').trim()
                if (line.isEmpty()) {
                    if (raw.startsWith(";LAYER:") || raw.startsWith(";LAYER_CHANGE")) {
                        if (layerBuilders.isNotEmpty() && layerBuilders.last().second.any { it.size > 0 }) {
                            currentLayerIdx++
                            layerBuilders.add(curZ to Array(4) { FloatList() })
                        }
                    }
                    continue
                }

                when {
                    line == "M82" -> relativeExtrusion = false
                    line == "M83" -> relativeExtrusion = true
                    line.startsWith("T") && line.length >= 2 && line[1].isDigit() -> {
                        val t = line.substring(1).takeWhile { it.isDigit() }.toIntOrNull()
                        if (t != null && t in 0..3) currentTool = t
                    }
                    line.startsWith("G92") -> {
                        parseAxis(line, 'E')?.let { curE = it }
                    }
                    line.startsWith("G0 ") || line.startsWith("G1 ") -> {
                        val nx = parseAxis(line, 'X') ?: curX
                        val ny = parseAxis(line, 'Y') ?: curY
                        val nz = parseAxis(line, 'Z') ?: curZ
                        val ne = parseAxis(line, 'E')

                        val isExtruding = if (ne != null) {
                            if (relativeExtrusion) ne > 0.0001f else ne > curE + 0.0001f
                        } else {
                            false
                        }

                        if (isExtruding && (nx != curX || ny != curY)) {
                            // Detect layer rise even if slicer omitted ;LAYER: comments
                            if (nz > currentLayerZ + 0.04f && layerBuilders.isNotEmpty() &&
                                layerBuilders.last().second.any { it.size > 0 }
                            ) {
                                currentLayerIdx++
                                currentLayerZ = nz
                                layerBuilders.add(nz to Array(4) { FloatList() })
                            } else if (layerBuilders.isEmpty()) {
                                currentLayerZ = nz
                            }

                            if (g1Counter % stride == 0) {
                                val toolLists = ensureLayer(nz)
                                val list = toolLists[currentTool]
                                list.add6(curX, curY, nz, nx, ny, nz)
                                keptSegments++
                            }
                            g1Counter++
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
        for ((z, arr) in layerBuilders) {
            val map = buildMap {
                for (t in 0..3) {
                    if (arr[t].size > 0) put(t, arr[t].toFloatArray())
                }
            }
            if (map.isNotEmpty()) {
                layers.add(GcodeLayerSegments(layerIndex = layers.size, zHeight = z, segmentsByTool = map))
            }
        }

        return GcodePreviewData(layers = layers, totalSegments = keptSegments)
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
}

