package com.forge.creator5.slicer

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

object StlUtils {

    data class StlSummary(
        val triangleCount: Int,
        val bounds: BoundingBox,
        val isBinary: Boolean
    )

    /**
     * Computes a ceiling decimation stride so the kept triangle count never exceeds [maxTriangles].
     */
    fun computePreviewStride(triCount: Int, maxTriangles: Int): Int {
        if (triCount <= 0 || maxTriangles <= 0 || triCount <= maxTriangles) return 1
        return ((triCount.toLong() + maxTriangles.toLong() - 1L) / maxTriangles.toLong())
            .toInt()
            .coerceAtLeast(1)
    }

    /**
     * Skips up to [bytes] bytes reliably across short InputStream skips.
     */
    fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        val scratch = ByteArray(1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (read <= 0) break
                remaining -= read
            }
        }
    }

    /**
     * Inspects a binary or ASCII STL file for triangle count and 3D bounding box.
     * Supports padded binary STLs, rejects corrupt/non-STL binary archives safely, and skips NaN/Inf vertices.
     */
    fun inspect(file: File): StlSummary {
        if (!file.exists()) {
            return StlSummary(0, BoundingBox(0f, 0f, 0f, 0f, 0f, 0f), isBinary = true)
        }
        val len = file.length()
        if (len < 15L) {
            return StlSummary(0, BoundingBox(0f, 0f, 0f, 0f, 0f, 0f), isBinary = true)
        }

        val prefixLen = minOf(len, 4096L).toInt()
        val prefix = ByteArray(prefixLen)
        val bytesRead = FileInputStream(file).use { input ->
            var total = 0
            while (total < prefixLen) {
                val r = input.read(prefix, total, prefixLen - total)
                if (r <= 0) break
                total += r
            }
            total
        }
        if (bytesRead < 15) {
            return StlSummary(0, BoundingBox(0f, 0f, 0f, 0f, 0f, 0f), isBinary = true)
        }

        // Reject common non-STL binary formats before attempting ASCII line reads
        val isZip = prefix[0] == 0x50.toByte() && prefix[1] == 0x4B.toByte() &&
            prefix[2] == 0x03.toByte() && prefix[3] == 0x04.toByte()
        val isPng = prefix[0] == 0x89.toByte() && prefix[1] == 0x50.toByte() &&
            prefix[2] == 0x4E.toByte() && prefix[3] == 0x47.toByte()
        val isJpg = prefix[0] == 0xFF.toByte() && prefix[1] == 0xD8.toByte() &&
            prefix[2] == 0xFF.toByte()
        val isPdf = prefix[0] == 0x25.toByte() && prefix[1] == 0x50.toByte() &&
            prefix[2] == 0x44.toByte() && prefix[3] == 0x46.toByte()
        if (isZip || isPng || isJpg || isPdf) {
            return StlSummary(0, BoundingBox(0f, 0f, 0f, 0f, 0f, 0f), isBinary = true)
        }

        // Exact binary STL size match first
        val rawTriCount = if (bytesRead >= 84) {
            ByteBuffer.wrap(prefix, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        } else {
            -1L
        }
        if (rawTriCount in 1L..50_000_000L && 84L + rawTriCount * 50L == len) {
            return inspectBinary(file, rawTriCount.toInt())
        }

        // ASCII STL detection (must have no NUL bytes, start with "solid", and contain STL keywords)
        var hasNul = false
        for (i in 0 until bytesRead) {
            if (prefix[i] == 0.toByte()) {
                hasNul = true
                break
            }
        }
        if (!hasNul) {
            val headText = String(prefix, 0, bytesRead, Charsets.US_ASCII)
            val trimmedHead = headText.trimStart()
            if (trimmedHead.startsWith("solid", ignoreCase = true) &&
                (headText.contains("facet", ignoreCase = true) ||
                    headText.contains("vertex", ignoreCase = true) ||
                    headText.contains("endsolid", ignoreCase = true))
            ) {
                return inspectAscii(file)
            }
        }

        // Padded or truncated binary STL fallback
        if (len >= 134L && rawTriCount in 1L..50_000_000L) {
            val maxAvailableTris = (len - 84L) / 50L
            if (maxAvailableTris > 0L) {
                return inspectBinary(file, minOf(rawTriCount, maxAvailableTris).toInt())
            }
        }

        return StlSummary(0, BoundingBox(0f, 0f, 0f, 0f, 0f, 0f), isBinary = true)
    }

    private fun inspectBinary(file: File, triCount: Int): StlSummary {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var validTris = 0

        val triBuf = ByteArray(50)
        val bb = ByteBuffer.wrap(triBuf).order(ByteOrder.LITTLE_ENDIAN)

        BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
            skipFully(input, 84L)
            repeat(triCount) {
                var offset = 0
                while (offset < 50) {
                    val read = input.read(triBuf, offset, 50 - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset == 50) {
                    val x1 = bb.getFloat(12); val y1 = bb.getFloat(16); val z1 = bb.getFloat(20)
                    val x2 = bb.getFloat(24); val y2 = bb.getFloat(28); val z2 = bb.getFloat(32)
                    val x3 = bb.getFloat(36); val y3 = bb.getFloat(40); val z3 = bb.getFloat(44)
                    if (x1.isFinite() && y1.isFinite() && z1.isFinite() &&
                        x2.isFinite() && y2.isFinite() && z2.isFinite() &&
                        x3.isFinite() && y3.isFinite() && z3.isFinite()
                    ) {
                        if (x1 < minX) minX = x1; if (x1 > maxX) maxX = x1
                        if (y1 < minY) minY = y1; if (y1 > maxY) maxY = y1
                        if (z1 < minZ) minZ = z1; if (z1 > maxZ) maxZ = z1
                        if (x2 < minX) minX = x2; if (x2 > maxX) maxX = x2
                        if (y2 < minY) minY = y2; if (y2 > maxY) maxY = y2
                        if (z2 < minZ) minZ = z2; if (z2 > maxZ) maxZ = z2
                        if (x3 < minX) minX = x3; if (x3 > maxX) maxX = x3
                        if (y3 < minY) minY = y3; if (y3 > maxY) maxY = y3
                        if (z3 < minZ) minZ = z3; if (z3 > maxZ) maxZ = z3
                        validTris++
                    }
                }
            }
        }

        return StlSummary(
            triangleCount = validTris,
            bounds = safeBounds(minX, minY, minZ, maxX, maxY, maxZ),
            isBinary = true
        )
    }

    private fun inspectAscii(file: File): StlSummary {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var vertexCount = 0
        val wsRe = Regex("\\s+")

        file.bufferedReader().useLines { lines ->
            for (raw in lines) {
                if (raw.length > 4096 || raw.indexOf('\u0000') >= 0) break
                val line = raw.trim()
                if (line.startsWith("vertex", ignoreCase = true) && line.length > 6 && line[6].isWhitespace()) {
                    val parts = line.split(wsRe)
                    if (parts.size >= 4) {
                        val x = parts[1].toFloatOrNull() ?: continue
                        val y = parts[2].toFloatOrNull() ?: continue
                        val z = parts[3].toFloatOrNull() ?: continue
                        if (x.isFinite() && y.isFinite() && z.isFinite()) {
                            if (x < minX) minX = x; if (x > maxX) maxX = x
                            if (y < minY) minY = y; if (y > maxY) maxY = y
                            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
                            vertexCount++
                        }
                    }
                }
            }
        }

        return StlSummary(
            triangleCount = vertexCount / 3,
            bounds = safeBounds(minX, minY, minZ, maxX, maxY, maxZ),
            isBinary = false
        )
    }

    /**
     * Writes triangles (flat array of 9 floats per triangle: v1x,v1y,v1z, v2x,v2y,v2z, v3x,v3y,v3z)
     * as a compact binary STL file.
     */
    fun writeBinaryStl(outFile: File, headerText: String, triangles: FloatArray): BoundingBox {
        val triCount = triangles.size / 9
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        val header = ByteArray(80)
        val label = headerText.toByteArray(Charsets.US_ASCII)
        System.arraycopy(label, 0, header, 0, minOf(label.size, 80))

        val countBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(triCount).array()
        val triBuf = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)

        BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
            out.write(header)
            out.write(countBuf)

            for (t in 0 until triCount) {
                val base = t * 9
                val x1 = triangles[base]; val y1 = triangles[base + 1]; val z1 = triangles[base + 2]
                val x2 = triangles[base + 3]; val y2 = triangles[base + 4]; val z2 = triangles[base + 5]
                val x3 = triangles[base + 6]; val y3 = triangles[base + 7]; val z3 = triangles[base + 8]

                // Face normal (u x v)
                val ux = x2 - x1; val uy = y2 - y1; val uz = z2 - z1
                val vx = x3 - x1; val vy = y3 - y1; val vz = z3 - z1
                val nx = uy * vz - uz * vy
                val ny = uz * vx - ux * vz
                val nz = ux * vy - uy * vx

                triBuf.clear()
                triBuf.putFloat(nx); triBuf.putFloat(ny); triBuf.putFloat(nz)
                triBuf.putFloat(x1); triBuf.putFloat(y1); triBuf.putFloat(z1)
                triBuf.putFloat(x2); triBuf.putFloat(y2); triBuf.putFloat(z2)
                triBuf.putFloat(x3); triBuf.putFloat(y3); triBuf.putFloat(z3)
                triBuf.putShort(0)
                out.write(triBuf.array())

                for (k in 0 until 3) {
                    val x = triangles[base + k * 3]
                    val y = triangles[base + k * 3 + 1]
                    val z = triangles[base + k * 3 + 2]
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (z < minZ) minZ = z
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                    if (z > maxZ) maxZ = z
                }
            }
        }

        return safeBounds(minX, minY, minZ, maxX, maxY, maxZ)
    }

    /**
     * Translates an STL file by (dx, dy, dz) into [outFile], preserving internal geometry
     * and returning the new bounding box. Fast O(1)-memory streaming for binary STLs.
     */
    fun translateStl(
        inFile: File,
        outFile: File,
        dx: Float,
        dy: Float,
        dz: Float
    ): BoundingBox {
        if (dx == 0f && dy == 0f && dz == 0f) {
            if (inFile.absolutePath != outFile.absolutePath) {
                inFile.copyTo(outFile, overwrite = true)
            }
            return inspect(outFile).bounds
        }
        val summary = inspect(inFile)
        if (summary.triangleCount <= 0) {
            if (inFile.absolutePath != outFile.absolutePath) {
                inFile.copyTo(outFile, overwrite = true)
            }
            return summary.bounds
        }
        if (summary.isBinary) {
            val triCount = ((inFile.length() - 84L) / 50L).toInt().coerceAtLeast(0)
            var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY; var minZ = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY
            val header = ByteArray(84)
            val triBuf = ByteArray(50)
            val bb = ByteBuffer.wrap(triBuf).order(ByteOrder.LITTLE_ENDIAN)

            BufferedInputStream(FileInputStream(inFile), 64 * 1024).use { input ->
                var hdrRead = 0
                while (hdrRead < 84) {
                    val r = input.read(header, hdrRead, 84 - hdrRead)
                    if (r <= 0) break
                    hdrRead += r
                }
                ByteBuffer.wrap(header, 80, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(triCount)
                BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                    out.write(header)
                    repeat(triCount) {
                        var offset = 0
                        while (offset < 50) {
                            val r = input.read(triBuf, offset, 50 - offset)
                            if (r <= 0) break
                            offset += r
                        }
                        if (offset == 50) {
                            val x1 = bb.getFloat(12); val y1 = bb.getFloat(16); val z1 = bb.getFloat(20)
                            val x2 = bb.getFloat(24); val y2 = bb.getFloat(28); val z2 = bb.getFloat(32)
                            val x3 = bb.getFloat(36); val y3 = bb.getFloat(40); val z3 = bb.getFloat(44)
                            if (x1.isFinite() && y1.isFinite() && z1.isFinite() &&
                                x2.isFinite() && y2.isFinite() && z2.isFinite() &&
                                x3.isFinite() && y3.isFinite() && z3.isFinite()
                            ) {
                                for (v in 0 until 3) {
                                    val base = 12 + v * 12
                                    val x = bb.getFloat(base) + dx
                                    val y = bb.getFloat(base + 4) + dy
                                    val z = bb.getFloat(base + 8) + dz
                                    bb.putFloat(base, x)
                                    bb.putFloat(base + 4, y)
                                    bb.putFloat(base + 8, z)
                                    if (x < minX) minX = x; if (x > maxX) maxX = x
                                    if (y < minY) minY = y; if (y > maxY) maxY = y
                                    if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
                                }
                            }
                            out.write(triBuf)
                        }
                    }
                }
            }
            return safeBounds(minX, minY, minZ, maxX, maxY, maxZ)
        }
        return writeTransformedBinaryStl(
            inFile = inFile,
            outFile = outFile,
            pivotX = 0f,
            pivotY = 0f,
            pivotZ = 0f,
            transform = PartTransform(offsetX = dx, offsetY = dy),
            dropMinZ = -dz,
            bedCenterX = 0f,
            bedCenterY = 0f
        )
    }

    /**
     * Streams a binary or ASCII STL through (center -> scale -> rotate X/Y/Z -> drop Z=0 -> translate to bed X/Y)
     * in O(1) memory, producing a binary STL at the exact orientation, scale, and position shown in 3D.
     */
    fun writeTransformedBinaryStl(
        inFile: File,
        outFile: File,
        pivotX: Float,
        pivotY: Float,
        pivotZ: Float,
        transform: PartTransform,
        dropMinZ: Float,
        bedCenterX: Float = 0f,
        bedCenterY: Float = 0f
    ): BoundingBox {
        val summary = inspect(inFile)

        val s = transform.scaleFactor
        val rx = Math.toRadians(transform.rotX.toDouble())
        val ry = Math.toRadians(transform.rotY.toDouble())
        val rz = Math.toRadians(transform.rotZ.toDouble())
        val cx = cos(rx).toFloat(); val sx = sin(rx).toFloat()
        val cy = cos(ry).toFloat(); val sy = sin(ry).toFloat()
        val cz = cos(rz).toFloat(); val sz = sin(rz).toFloat()

        fun transformPoint(x: Float, y: Float, z: Float): Triple<Float, Float, Float> {
            val px = (x - pivotX) * s
            val py = (y - pivotY) * s
            val pz = (z - pivotZ) * s

            // Rotate X
            val y1 = py * cx - pz * sx
            val z1 = py * sx + pz * cx
            // Rotate Y
            val x2 = px * cy + z1 * sy
            val z2 = -px * sy + z1 * cy
            // Rotate Z
            val x3 = x2 * cz - y1 * sz
            val y3 = x2 * sz + y1 * cz

            return Triple(
                x3 + bedCenterX + transform.offsetX,
                y3 + bedCenterY + transform.offsetY,
                z2 - dropMinZ
            )
        }

        val triCount = summary.triangleCount
        val header = ByteArray(80)
        val label = "Forge Transformed STL".toByteArray(Charsets.US_ASCII)
        System.arraycopy(label, 0, header, 0, minOf(label.size, 80))
        val countBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(triCount).array()
        val outBb = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)

        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY; var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY

        fun emitTransformedTriangle(
            out: BufferedOutputStream,
            ax: Float, ay: Float, az: Float,
            bx: Float, by: Float, bz: Float,
            cxIn: Float, cyIn: Float, czIn: Float
        ) {
            val (x1, y1, z1) = transformPoint(ax, ay, az)
            val (x2, y2, z2) = transformPoint(bx, by, bz)
            val (x3, y3, z3) = transformPoint(cxIn, cyIn, czIn)

            val ux = x2 - x1; val uy = y2 - y1; val uz = z2 - z1
            val vx = x3 - x1; val vy = y3 - y1; val vz = z3 - z1
            val nx = uy * vz - uz * vy
            val ny = uz * vx - ux * vz
            val nz = ux * vy - uy * vx

            outBb.clear()
            outBb.putFloat(nx); outBb.putFloat(ny); outBb.putFloat(nz)
            outBb.putFloat(x1); outBb.putFloat(y1); outBb.putFloat(z1)
            outBb.putFloat(x2); outBb.putFloat(y2); outBb.putFloat(z2)
            outBb.putFloat(x3); outBb.putFloat(y3); outBb.putFloat(z3)
            outBb.putShort(0)
            out.write(outBb.array())

            if (x1 < minX) minX = x1; if (y1 < minY) minY = y1; if (z1 < minZ) minZ = z1
            if (x1 > maxX) maxX = x1; if (y1 > maxY) maxY = y1; if (z1 > maxZ) maxZ = z1
            if (x2 < minX) minX = x2; if (y2 < minY) minY = y2; if (z2 < minZ) minZ = z2
            if (x2 > maxX) maxX = x2; if (y2 > maxY) maxY = y2; if (z2 > maxZ) maxZ = z2
            if (x3 < minX) minX = x3; if (y3 < minY) minY = y3; if (z3 < minZ) minZ = z3
            if (x3 > maxX) maxX = x3; if (y3 > maxY) maxY = y3; if (z3 > maxZ) maxZ = z3
        }

        if (summary.isBinary) {
            val rawHeaderCount = run {
                val h = ByteArray(84)
                FileInputStream(inFile).use { it.read(h) }
                ByteBuffer.wrap(h, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            }
            val avail = ((inFile.length() - 84L) / 50L).coerceAtLeast(0L)
            val recordCount = minOf(rawHeaderCount, avail).toInt()
            val inTri = ByteArray(50)
            val inBb = ByteBuffer.wrap(inTri).order(ByteOrder.LITTLE_ENDIAN)
            BufferedInputStream(FileInputStream(inFile), 64 * 1024).use { input ->
                skipFully(input, 84L)
                BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                    out.write(header)
                    out.write(countBuf)

                    repeat(recordCount) {
                        var offset = 0
                        while (offset < 50) {
                            val r = input.read(inTri, offset, 50 - offset)
                            if (r <= 0) break
                            offset += r
                        }
                        if (offset == 50) {
                            val x1 = inBb.getFloat(12); val y1 = inBb.getFloat(16); val z1 = inBb.getFloat(20)
                            val x2 = inBb.getFloat(24); val y2 = inBb.getFloat(28); val z2 = inBb.getFloat(32)
                            val x3 = inBb.getFloat(36); val y3 = inBb.getFloat(40); val z3 = inBb.getFloat(44)
                            if (x1.isFinite() && y1.isFinite() && z1.isFinite() &&
                                x2.isFinite() && y2.isFinite() && z2.isFinite() &&
                                x3.isFinite() && y3.isFinite() && z3.isFinite()
                            ) {
                                emitTransformedTriangle(out, x1, y1, z1, x2, y2, z2, x3, y3, z3)
                            }
                        }
                    }
                }
            }
        } else {
            val verts = FloatArray(9)
            var vIdx = 0
            val wsRe = Regex("\\s+")
            BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                out.write(header)
                out.write(countBuf)
                inFile.bufferedReader().useLines { lines ->
                    for (raw in lines) {
                        val line = raw.trim()
                        if (line.startsWith("vertex", ignoreCase = true) && line.length > 6 && line[6].isWhitespace()) {
                            val parts = line.split(wsRe)
                            if (parts.size >= 4) {
                                val x = parts[1].toFloatOrNull() ?: continue
                                val y = parts[2].toFloatOrNull() ?: continue
                                val z = parts[3].toFloatOrNull() ?: continue
                                if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
                                val base = vIdx * 3
                                verts[base] = x
                                verts[base + 1] = y
                                verts[base + 2] = z
                                vIdx++
                                if (vIdx == 3) {
                                    emitTransformedTriangle(
                                        out,
                                        verts[0], verts[1], verts[2],
                                        verts[3], verts[4], verts[5],
                                        verts[6], verts[7], verts[8]
                                    )
                                    vIdx = 0
                                }
                            }
                        }
                    }
                }
            }
        }

        return safeBounds(minX, minY, minZ, maxX, maxY, maxZ)
    }

    /**
     * Computes the transformed minimum Z across an assembly's combined bounding-box corners
     * so the entire assembly drops cleanly onto Z = 0 on the Creator 5 build plate.
     */
    fun computeRotatedBounds(
        combined: BoundingBox,
        transform: PartTransform
    ): BoundingBox {
        val pivotX = (combined.minX + combined.maxX) / 2f
        val pivotY = (combined.minY + combined.maxY) / 2f
        val pivotZ = (combined.minZ + combined.maxZ) / 2f
        val s = transform.scaleFactor

        val rx = Math.toRadians(transform.rotX.toDouble())
        val ry = Math.toRadians(transform.rotY.toDouble())
        val rz = Math.toRadians(transform.rotZ.toDouble())
        val cx = cos(rx).toFloat(); val sx = sin(rx).toFloat()
        val cy = cos(ry).toFloat(); val sy = sin(ry).toFloat()
        val cz = cos(rz).toFloat(); val sz = sin(rz).toFloat()

        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY; var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY

        val xs = floatArrayOf(combined.minX, combined.maxX)
        val ys = floatArrayOf(combined.minY, combined.maxY)
        val zs = floatArrayOf(combined.minZ, combined.maxZ)
        for (x in xs) for (y in ys) for (z in zs) {
            val px = (x - pivotX) * s
            val py = (y - pivotY) * s
            val pz = (z - pivotZ) * s
            val y1 = py * cx - pz * sx
            val z1 = py * sx + pz * cx
            val x2 = px * cy + z1 * sy
            val z2 = -px * sy + z1 * cy
            val x3 = x2 * cz - y1 * sz
            val y3 = x2 * sz + y1 * cz
            if (x3 < minX) minX = x3
            if (y3 < minY) minY = y3
            if (z2 < minZ) minZ = z2
            if (x3 > maxX) maxX = x3
            if (y3 > maxY) maxY = y3
            if (z2 > maxZ) maxZ = z2
        }
        return safeBounds(minX, minY, minZ, maxX, maxY, maxZ)
    }

    private fun safeBounds(
        minX: Float, minY: Float, minZ: Float,
        maxX: Float, maxY: Float, maxZ: Float
    ): BoundingBox {
        if (!minX.isFinite()) return BoundingBox(0f, 0f, 0f, 0f, 0f, 0f)
        return BoundingBox(minX, minY, minZ, maxX, maxY, maxZ)
    }
}

