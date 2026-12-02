package com.forge.creator5.ui

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import com.forge.creator5.slicer.BoundingBox
import com.forge.creator5.slicer.GcodePreviewData
import com.forge.creator5.slicer.MeshPart
import com.forge.creator5.slicer.PartTransform
import com.forge.creator5.slicer.StlUtils
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class ViewportMode {
    MODEL_3D,
    SLICED_LAYERS
}

/**
 * Interactive OpenGL ES 2.0 3D Build Plate (256 x 256 x 256 mm) for the FlashForge Creator 5.
 * - 24-bit depth buffer (eliminates Z-fighting grain)
 * - 3-point studio lighting with normalized face normals
 * - Auto-framing camera on model load
 * - High-contrast sliced layer preview with glowing active top layer & per-layer striping
 */
@Composable
fun BuildPlate3DView(
    parts: List<MeshPart>,
    slotColors: List<Color>,
    transform: PartTransform,
    mode: ViewportMode,
    gcodePreview: GcodePreviewData?,
    maxVisibleLayer: Int,
    bedWidthMm: Float = 256f,
    bedDepthMm: Float = 256f,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            ForgeGLSurfaceView(context)
        },
        update = { view ->
            view.updateScene(
                parts = parts,
                slotColors = slotColors,
                transform = transform,
                mode = mode,
                gcodePreview = gcodePreview,
                maxVisibleLayer = maxVisibleLayer,
                bedWidthMm = bedWidthMm,
                bedDepthMm = bedDepthMm
            )
        }
    )
}

private class ForgeGLSurfaceView(context: Context) : GLSurfaceView(context) {
    private val renderer = BuildPlateRenderer()
    private var lastX = 0f
    private var lastY = 0f
    private var isScaling = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                renderer.zoomBy(1f / detector.scaleFactor)
                requestRender()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
            }
        }
    )

    init {
        setEGLContextClientVersion(2)
        // Request 24-bit depth buffer to prevent Z-fighting / grainy artifacts on curved meshes
        setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun updateScene(
        parts: List<MeshPart>,
        slotColors: List<Color>,
        transform: PartTransform,
        mode: ViewportMode,
        gcodePreview: GcodePreviewData?,
        maxVisibleLayer: Int,
        bedWidthMm: Float,
        bedDepthMm: Float
    ) {
        queueEvent {
            renderer.setScene(
                parts = parts,
                colors = slotColors,
                newTransform = transform,
                newMode = mode,
                gcodePreview = gcodePreview,
                visibleLayer = maxVisibleLayer,
                newBedWidth = bedWidthMm,
                newBedDepth = bedDepthMm
            )
        }
        requestRender()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isScaling && event.pointerCount == 1) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    renderer.orbitBy(dx * 0.45f, dy * 0.45f)
                    lastX = event.x
                    lastY = event.y
                    requestRender()
                }
            }
        }
        return true
    }
}

private class BuildPlateRenderer : GLSurfaceView.Renderer {

    @Volatile private var bedWidth = 256f
    @Volatile private var bedDepth = 256f
    @Volatile private var gridDirty = true

    @Volatile private var azimuthDeg = 35f
    @Volatile private var elevationDeg = 32f
    @Volatile private var distance = 260f
    @Volatile private var targetZ = 20f

    private var mode = ViewportMode.MODEL_3D
    private var maxVisibleLayer = Int.MAX_VALUE
    private var slotColors: List<FloatArray> = defaultToolColors()
    private var transform = PartTransform()
    private var combinedRawBounds: BoundingBox? = null

    private var meshSignature = ""
    private var loadedMeshes: List<GpuMesh> = emptyList()

    private var gcodeRef: GcodePreviewData? = null
    private var gpuLayers: List<GpuLayer> = emptyList()

    private lateinit var gridBuffer: FloatBuffer
    private var gridVertexCount = 0

    private var litProgram = 0
    private var flatProgram = 0

    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val rotationMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val modelMvpMatrix = FloatArray(16)

    private class GpuMesh(
        val vertexBuffer: FloatBuffer,
        val normalBuffer: FloatBuffer,
        val vertexCount: Int,
        var toolhead: Int
    )

    private class GpuBeadMesh(
        val buffer: FloatBuffer,
        val vertexCount: Int
    )

    private class GpuLayer(
        val layerIndex: Int,
        val zHeight: Float,
        val byTool: Map<Int, GpuBeadMesh>
    )

    fun orbitBy(dAzimuth: Float, dElevation: Float) {
        // Full 360° horizontal and vertical orbit (inspect underside for overhangs/supports too)
        azimuthDeg = (azimuthDeg - dAzimuth + 360f) % 360f
        elevationDeg = (elevationDeg + dElevation + 360f) % 360f
    }

    fun zoomBy(factor: Float) {
        distance = (distance * factor).coerceIn(35f, 750f)
    }

    fun setScene(
        parts: List<MeshPart>,
        colors: List<Color>,
        newTransform: PartTransform,
        newMode: ViewportMode,
        gcodePreview: GcodePreviewData?,
        visibleLayer: Int,
        newBedWidth: Float,
        newBedDepth: Float
    ) {
        val clampedW = newBedWidth.coerceAtLeast(20f)
        val clampedD = newBedDepth.coerceAtLeast(20f)
        if (kotlin.math.abs(clampedW - bedWidth) > 0.1f || kotlin.math.abs(clampedD - bedDepth) > 0.1f) {
            bedWidth = clampedW
            bedDepth = clampedD
            gridDirty = true
        }
        mode = newMode
        transform = newTransform
        maxVisibleLayer = visibleLayer
        // Lift very dark filament colors (like #1B1B1B black PLA) slightly so they stay legible on dark canvas
        slotColors = colors.map { c ->
            floatArrayOf(
                c.red.coerceAtLeast(0.24f),
                c.green.coerceAtLeast(0.24f),
                c.blue.coerceAtLeast(0.26f),
                1f
            )
        }.ifEmpty { defaultToolColors() }

        val renderableParts = parts.filterNot { it.isNegativePart }
        val sig = renderableParts.joinToString("|") { "${it.id}:${it.stlFile.absolutePath}:${it.stlFile.length()}" }
        if (sig != meshSignature) {
            meshSignature = sig
            combinedRawBounds = if (renderableParts.isEmpty()) null else BoundingBox(
                minX = renderableParts.minOf { it.bounds.minX },
                minY = renderableParts.minOf { it.bounds.minY },
                minZ = renderableParts.minOf { it.bounds.minZ },
                maxX = renderableParts.maxOf { it.bounds.maxX },
                maxY = renderableParts.maxOf { it.bounds.maxY },
                maxZ = renderableParts.maxOf { it.bounds.maxZ }
            )
            loadedMeshes = buildCenteredGpuMeshes(renderableParts)

            // Auto-frame camera to fit the newly loaded model cleanly
            combinedRawBounds?.let { b ->
                val maxDim = maxOf(b.sizeX, b.sizeY, b.sizeZ, 25f)
                distance = (maxDim * 2.4f).coerceIn(70f, 420f)
                targetZ = (b.sizeZ * 0.45f).coerceIn(8f, 128f)
            }
        } else {
            renderableParts.forEachIndexed { i, p ->
                loadedMeshes.getOrNull(i)?.toolhead = p.toolhead
            }
        }

        if (gcodePreview !== gcodeRef) {
            gcodeRef = gcodePreview
            gpuLayers = gcodePreview?.layers?.map { layer ->
                val map = layer.segmentsByTool.mapValues { (_, arr) ->
                    buildBeadMesh(arr, layer.layerHeight)
                }
                GpuLayer(layer.layerIndex, layer.zHeight, map)
            }.orEmpty()
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.07f, 0.08f, 0.11f, 1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LEQUAL)

        flatProgram = compileProgram(FLAT_VS, FLAT_FS)
        litProgram = compileProgram(LIT_VS, LIT_FS)
        buildGridGeometry()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        val aspect = width.toFloat() / maxOf(1, height).toFloat()
        // Tighter near/far planes preserve depth precision and eliminate grainy Z-fighting
        Matrix.perspectiveM(projMatrix, 0, 42f, aspect, 5f, 1500f)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        if (gridDirty) {
            buildGridGeometry()
            gridDirty = false
        }
        val halfBedX = bedWidth / 2f
        val halfBedY = bedDepth / 2f

        val azRad = Math.toRadians(azimuthDeg.toDouble())
        val elRad = Math.toRadians(elevationDeg.toDouble())
        val cosEl = cos(elRad).toFloat()
        val sinEl = sin(elRad).toFloat()
        // Flip camera up-vector smoothly when orbiting upside-down past +/-90° for seamless 360° rotation
        val upZ = if (cosEl >= 0f) 1f else -1f
        val camX = halfBedX + (distance * cosEl * sin(azRad).toFloat())
        val camY = halfBedY - (distance * cosEl * cos(azRad).toFloat())
        val camZ = targetZ + (distance * sinEl)

        Matrix.setLookAtM(
            viewMatrix, 0,
            camX, camY, camZ,
            halfBedX, halfBedY, targetZ,
            0f, 0f, upZ
        )
        Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)

        // 1. Draw build plate grid
        GLES20.glLineWidth(1.5f)
        drawLines(gridBuffer, gridVertexCount, floatArrayOf(0.22f, 0.26f, 0.34f, 1f))

        // 2. Draw either Pre-Slice 3D Models or Post-Slice Lit 3D Bead Toolpaths
        if (mode == ViewportMode.SLICED_LAYERS && gpuLayers.isNotEmpty()) {
            val topVisible = maxVisibleLayer.coerceIn(0, gpuLayers.last().layerIndex)
            for (layer in gpuLayers) {
                if (layer.layerIndex > topVisible) break
                val isTopLayer = layer.layerIndex == topVisible
                // Subtle alternating shade per layer so individual layer lines read crisply
                val stripe = if (layer.layerIndex % 2 == 0) 1.0f else 0.90f
                val depthFade = 0.78f + 0.22f * (layer.layerIndex.toFloat() / maxOf(1, topVisible).toFloat())
                val mult = if (isTopLayer) 1.18f else stripe * depthFade

                for ((tool, beadMesh) in layer.byTool) {
                    val baseCol = slotColors.getOrElse(tool) { floatArrayOf(1f, 0.42f, 0.21f, 1f) }
                    val col = floatArrayOf(
                        (baseCol[0] * mult).coerceIn(0.16f, 1f),
                        (baseCol[1] * mult).coerceIn(0.16f, 1f),
                        (baseCol[2] * mult).coerceIn(0.16f, 1f),
                        1f
                    )
                    drawLitBeadMesh(beadMesh, col)
                }
            }
        } else {
            val raw = combinedRawBounds
            if (raw != null && loadedMeshes.isNotEmpty()) {
                val rotBounds = StlUtils.computeRotatedBounds(raw, transform)
                val dropZ = -rotBounds.minZ

                Matrix.setIdentityM(rotationMatrix, 0)
                Matrix.rotateM(rotationMatrix, 0, transform.rotZ, 0f, 0f, 1f)
                Matrix.rotateM(rotationMatrix, 0, transform.rotY, 0f, 1f, 0f)
                Matrix.rotateM(rotationMatrix, 0, transform.rotX, 1f, 0f, 0f)

                Matrix.setIdentityM(modelMatrix, 0)
                Matrix.translateM(modelMatrix, 0, halfBedX + transform.offsetX, halfBedY + transform.offsetY, dropZ)
                Matrix.rotateM(modelMatrix, 0, transform.rotZ, 0f, 0f, 1f)
                Matrix.rotateM(modelMatrix, 0, transform.rotY, 0f, 1f, 0f)
                Matrix.rotateM(modelMatrix, 0, transform.rotX, 1f, 0f, 0f)
                Matrix.scaleM(modelMatrix, 0, transform.scaleFactor, transform.scaleFactor, transform.scaleFactor)
                Matrix.multiplyMM(modelMvpMatrix, 0, mvpMatrix, 0, modelMatrix, 0)
            } else {
                Matrix.setIdentityM(rotationMatrix, 0)
                System.arraycopy(mvpMatrix, 0, modelMvpMatrix, 0, 16)
            }
            for (mesh in loadedMeshes) {
                val col = slotColors.getOrElse(mesh.toolhead) { floatArrayOf(1f, 0.42f, 0.21f, 1f) }
                drawLitMesh(mesh, col)
            }
        }
    }

    private fun drawLines(buffer: FloatBuffer, vertexCount: Int, color: FloatArray) {
        if (vertexCount <= 0) return
        GLES20.glUseProgram(flatProgram)
        val posHandle = GLES20.glGetAttribLocation(flatProgram, "aPos")
        val mvpHandle = GLES20.glGetUniformLocation(flatProgram, "uMvp")
        val colHandle = GLES20.glGetUniformLocation(flatProgram, "uColor")

        GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniform4fv(colHandle, 1, color, 0)
        GLES20.glEnableVertexAttribArray(posHandle)
        buffer.position(0)
        GLES20.glVertexAttribPointer(posHandle, 3, GLES20.GL_FLOAT, false, 0, buffer)
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, vertexCount)
        GLES20.glDisableVertexAttribArray(posHandle)
    }

    private fun drawLitMesh(mesh: GpuMesh, color: FloatArray) {
        if (mesh.vertexCount <= 0) return
        GLES20.glUseProgram(litProgram)
        val posHandle = GLES20.glGetAttribLocation(litProgram, "aPos")
        val normHandle = GLES20.glGetAttribLocation(litProgram, "aNormal")
        val mvpHandle = GLES20.glGetUniformLocation(litProgram, "uMvp")
        val rotHandle = GLES20.glGetUniformLocation(litProgram, "uRot")
        val colHandle = GLES20.glGetUniformLocation(litProgram, "uColor")

        GLES20.glUniformMatrix4fv(mvpHandle, 1, false, modelMvpMatrix, 0)
        GLES20.glUniformMatrix4fv(rotHandle, 1, false, rotationMatrix, 0)
        GLES20.glUniform4fv(colHandle, 1, color, 0)

        GLES20.glEnableVertexAttribArray(posHandle)
        mesh.vertexBuffer.position(0)
        GLES20.glVertexAttribPointer(posHandle, 3, GLES20.GL_FLOAT, false, 0, mesh.vertexBuffer)

        GLES20.glEnableVertexAttribArray(normHandle)
        mesh.normalBuffer.position(0)
        GLES20.glVertexAttribPointer(normHandle, 3, GLES20.GL_FLOAT, false, 0, mesh.normalBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, mesh.vertexCount)

        GLES20.glDisableVertexAttribArray(posHandle)
        GLES20.glDisableVertexAttribArray(normHandle)
    }

    private fun drawLitBeadMesh(mesh: GpuBeadMesh, color: FloatArray) {
        if (mesh.vertexCount <= 0) return
        GLES20.glUseProgram(litProgram)
        val posHandle = GLES20.glGetAttribLocation(litProgram, "aPos")
        val normHandle = GLES20.glGetAttribLocation(litProgram, "aNormal")
        val mvpHandle = GLES20.glGetUniformLocation(litProgram, "uMvp")
        val rotHandle = GLES20.glGetUniformLocation(litProgram, "uRot")
        val colHandle = GLES20.glGetUniformLocation(litProgram, "uColor")

        GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(rotHandle, 1, false, identityMatrix, 0)
        GLES20.glUniform4fv(colHandle, 1, color, 0)

        val strideBytes = 6 * 4
        GLES20.glEnableVertexAttribArray(posHandle)
        mesh.buffer.position(0)
        GLES20.glVertexAttribPointer(posHandle, 3, GLES20.GL_FLOAT, false, strideBytes, mesh.buffer)

        GLES20.glEnableVertexAttribArray(normHandle)
        mesh.buffer.position(3)
        GLES20.glVertexAttribPointer(normHandle, 3, GLES20.GL_FLOAT, false, strideBytes, mesh.buffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, mesh.vertexCount)

        GLES20.glDisableVertexAttribArray(posHandle)
        GLES20.glDisableVertexAttribArray(normHandle)
    }

    /**
     * Expands 2D-per-layer line segments `[x1, y1, z1, x2, y2, z2, ...]` into a chamfered
     * 3D extruded filament bead (`GL_TRIANGLES`) with interleaved position+normal attributes.
     */
    private fun buildBeadMesh(segments: FloatArray, layerHeight: Float): GpuBeadMesh {
        val segCount = segments.size / 6
        if (segCount <= 0) {
            return GpuBeadMesh(toFloatBuffer(FloatArray(0)), 0)
        }
        val h = layerHeight.coerceIn(0.08f, 0.35f)
        val hwTop = 0.15f
        val hwBot = 0.22f
        val verts = FloatArray(segCount * 108)
        var out = 0

        fun emitVert(x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float) {
            verts[out++] = x
            verts[out++] = y
            verts[out++] = z
            verts[out++] = nx
            verts[out++] = ny
            verts[out++] = nz
        }

        fun emitQuad(
            x1: Float, y1: Float, z1: Float,
            x2: Float, y2: Float, z2: Float,
            x3: Float, y3: Float, z3: Float,
            x4: Float, y4: Float, z4: Float,
            nx: Float, ny: Float, nz: Float
        ) {
            emitVert(x1, y1, z1, nx, ny, nz)
            emitVert(x2, y2, z2, nx, ny, nz)
            emitVert(x3, y3, z3, nx, ny, nz)
            emitVert(x1, y1, z1, nx, ny, nz)
            emitVert(x3, y3, z3, nx, ny, nz)
            emitVert(x4, y4, z4, nx, ny, nz)
        }

        for (i in 0 until segCount) {
            val base = i * 6
            val x1 = segments[base]
            val y1 = segments[base + 1]
            val z1 = segments[base + 2]
            val x2 = segments[base + 3]
            val y2 = segments[base + 4]
            val z2 = segments[base + 5]

            val dx = x2 - x1
            val dy = y2 - y1
            val len = sqrt(dx * dx + dy * dy)
            if (len < 1e-4f) continue

            val px = -dy / len
            val py = dx / len

            val zTop1 = z1
            val zTop2 = z2
            val zBot1 = (z1 - h).coerceAtLeast(0f)
            val zBot2 = (z2 - h).coerceAtLeast(0f)

            val tl1x = x1 + px * hwTop; val tl1y = y1 + py * hwTop
            val tr1x = x1 - px * hwTop; val tr1y = y1 - py * hwTop
            val tl2x = x2 + px * hwTop; val tl2y = y2 + py * hwTop
            val tr2x = x2 - px * hwTop; val tr2y = y2 - py * hwTop

            val bl1x = x1 + px * hwBot; val bl1y = y1 + py * hwBot
            val br1x = x1 - px * hwBot; val br1y = y1 - py * hwBot
            val bl2x = x2 + px * hwBot; val bl2y = y2 + py * hwBot
            val br2x = x2 - px * hwBot; val br2y = y2 - py * hwBot

            // Top face
            emitQuad(
                tl1x, tl1y, zTop1,
                tr1x, tr1y, zTop1,
                tr2x, tr2y, zTop2,
                tl2x, tl2y, zTop2,
                0f, 0f, 1f
            )
            // Left beveled side
            val lnx = px * 0.89f; val lny = py * 0.89f
            emitQuad(
                bl1x, bl1y, zBot1,
                tl1x, tl1y, zTop1,
                tl2x, tl2y, zTop2,
                bl2x, bl2y, zBot2,
                lnx, lny, 0.45f
            )
            // Right beveled side
            emitQuad(
                tr1x, tr1y, zTop1,
                br1x, br1y, zBot1,
                br2x, br2y, zBot2,
                tr2x, tr2y, zTop2,
                -lnx, -lny, 0.45f
            )
        }

        val buffer = ByteBuffer.allocateDirect(out * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(verts, 0, out)
                position(0)
            }
        return GpuBeadMesh(buffer = buffer, vertexCount = out / 6)
    }

    private fun buildGridGeometry() {
        val step = 16f
        val w = bedWidth
        val d = bedDepth
        val lines = mutableListOf<Float>()
        var x = 0f
        while (x < w - 0.01f) {
            lines += listOf(x, 0f, 0f, x, d, 0f)
            x += step
        }
        lines += listOf(w, 0f, 0f, w, d, 0f)

        var y = 0f
        while (y < d - 0.01f) {
            lines += listOf(0f, y, 0f, w, y, 0f)
            y += step
        }
        lines += listOf(0f, d, 0f, w, d, 0f)

        gridVertexCount = lines.size / 3
        gridBuffer = toFloatBuffer(lines.toFloatArray())
    }

    private fun buildCenteredGpuMeshes(parts: List<MeshPart>): List<GpuMesh> {
        val raw = combinedRawBounds ?: return emptyList()
        val offsetX = -(raw.minX + raw.maxX) / 2f
        val offsetY = -(raw.minY + raw.maxY) / 2f
        val offsetZ = -(raw.minZ + raw.maxZ) / 2f

        return parts.mapNotNull { part ->
            loadStlToGpu(part.stlFile, part.toolhead, offsetX, offsetY, offsetZ)
        }
    }

    private fun loadStlToGpu(
        file: File,
        toolhead: Int,
        ox: Float,
        oy: Float,
        oz: Float,
        maxTriangles: Int = 600_000
    ): GpuMesh? {
        if (!file.exists()) return null
        val len = file.length()
        if (len >= 84) {
            val header = ByteArray(84)
            FileInputStream(file).use { it.read(header) }
            val triCount = ByteBuffer.wrap(header, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (triCount > 0 && 84L + triCount.toLong() * 50L == len) {
                val stride = maxOf(1, triCount / maxTriangles)
                val kept = (triCount + stride - 1) / stride
                val verts = FloatArray(kept * 9)
                val norms = FloatArray(kept * 9)
                val triBuf = ByteArray(50)
                val bb = ByteBuffer.wrap(triBuf).order(ByteOrder.LITTLE_ENDIAN)
                var out = 0

                BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
                    input.skip(84)
                    for (i in 0 until triCount) {
                        var readTotal = 0
                        while (readTotal < 50) {
                            val r = input.read(triBuf, readTotal, 50 - readTotal)
                            if (r <= 0) break
                            readTotal += r
                        }
                        if (readTotal == 50 && i % stride == 0 && out + 9 <= verts.size) {
                            val x1 = bb.getFloat(12) + ox; val y1 = bb.getFloat(16) + oy; val z1 = bb.getFloat(20) + oz
                            val x2 = bb.getFloat(24) + ox; val y2 = bb.getFloat(28) + oy; val z2 = bb.getFloat(32) + oz
                            val x3 = bb.getFloat(36) + ox; val y3 = bb.getFloat(40) + oy; val z3 = bb.getFloat(44) + oz

                            // Always compute crisp, unit-length geometric face normal
                            val ux = x2 - x1; val uy = y2 - y1; val uz = z2 - z1
                            val vx = x3 - x1; val vy = y3 - y1; val vz = z3 - z1
                            var fnx = uy * vz - uz * vy
                            var fny = uz * vx - ux * vz
                            var fnz = ux * vy - uy * vx
                            val mag = sqrt(fnx * fnx + fny * fny + fnz * fnz)
                            if (mag > 1e-7f) {
                                fnx /= mag; fny /= mag; fnz /= mag
                            } else {
                                fnx = 0f; fny = 0f; fnz = 1f
                            }

                            verts[out] = x1; verts[out + 1] = y1; verts[out + 2] = z1
                            verts[out + 3] = x2; verts[out + 4] = y2; verts[out + 5] = z2
                            verts[out + 6] = x3; verts[out + 7] = y3; verts[out + 8] = z3

                            for (k in 0 until 3) {
                                norms[out + k * 3] = fnx
                                norms[out + k * 3 + 1] = fny
                                norms[out + k * 3 + 2] = fnz
                            }
                            out += 9
                        }
                    }
                }
                return GpuMesh(
                    vertexBuffer = toFloatBuffer(verts),
                    normalBuffer = toFloatBuffer(norms),
                    vertexCount = out / 3,
                    toolhead = toolhead
                )
            }
        }
        return null
    }

    private fun toFloatBuffer(arr: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(arr.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(arr)
                position(0)
            }

    private fun compileProgram(vsSrc: String, fsSrc: String): Int {
        val vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER).also {
            GLES20.glShaderSource(it, vsSrc)
            GLES20.glCompileShader(it)
        }
        val fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER).also {
            GLES20.glShaderSource(it, fsSrc)
            GLES20.glCompileShader(it)
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
    }

    companion object {
        private fun defaultToolColors() = listOf(
            floatArrayOf(0.95f, 0.95f, 0.95f, 1f),
            floatArrayOf(0.22f, 0.74f, 0.97f, 1f),
            floatArrayOf(1.00f, 0.42f, 0.21f, 1f),
            floatArrayOf(0.32f, 0.34f, 0.38f, 1f)
        )

        private const val FLAT_VS = """
            uniform mat4 uMvp;
            attribute vec3 aPos;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val FLAT_FS = """
            precision mediump float;
            uniform vec4 uColor;
            void main() {
                gl_FragColor = uColor;
            }
        """

        private const val LIT_VS = """
            uniform mat4 uMvp;
            uniform mat4 uRot;
            attribute vec3 aPos;
            attribute vec3 aNormal;
            varying vec3 vNormal;
            void main() {
                vNormal = normalize((uRot * vec4(aNormal, 0.0)).xyz);
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val LIT_FS = """
            precision mediump float;
            uniform vec4 uColor;
            varying vec3 vNormal;
            void main() {
                vec3 n = normalize(vNormal);
                // 3-point studio lighting: warm key, cool fill, subtle top hemisphere
                vec3 keyDir = normalize(vec3(0.55, -0.60, 0.80));
                vec3 fillDir = normalize(vec3(-0.65, 0.45, 0.40));
                float key = max(dot(n, keyDir), 0.0);
                float backKey = max(dot(-n, keyDir), 0.0) * 0.35;
                float fill = max(dot(n, fillDir), 0.0) * 0.30;
                float hemi = 0.25 + 0.15 * (n.z * 0.5 + 0.5);
                float shade = clamp(hemi + key * 0.65 + backKey + fill, 0.22, 1.05);
                gl_FragColor = vec4(uColor.rgb * shade, uColor.a);
            }
        """
    }
}
