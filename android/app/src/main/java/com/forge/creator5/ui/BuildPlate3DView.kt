package com.forge.creator5.ui

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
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
    showTravelMoves: Boolean = true,
    activeLayerMoveLimit: Int = Int.MAX_VALUE,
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
                showTravelMoves = showTravelMoves,
                activeLayerMoveLimit = activeLayerMoveLimit,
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
        showTravelMoves: Boolean,
        activeLayerMoveLimit: Int,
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
                newShowTravelMoves = showTravelMoves,
                newActiveLayerMoveLimit = activeLayerMoveLimit,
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
    private var showTravelMoves = true
    private var activeLayerMoveLimit = Int.MAX_VALUE
    private var slotColors: List<FloatArray> = defaultToolColors()
    private var transform = PartTransform()
    private var combinedRawBounds: BoundingBox? = null

    private var meshSignature = ""
    private var loadedMeshes: List<GpuMesh> = emptyList()

    private var gcodeRef: GcodePreviewData? = null
    private var gpuLayers: List<GpuLayer> = emptyList()
    private var activeLayerCache: ActiveLayerPlaybackCache? = null

    private var nozzleTipMesh: GpuMesh? = null
    private var nozzleCollarMesh: GpuMesh? = null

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
    private val nozzleModelMatrix = FloatArray(16)
    private val nozzleMvpMatrix = FloatArray(16)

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
        val byTool: Map<Int, GpuBeadMesh>,
        val travelBuffer: FloatBuffer?,
        val travelVertexCount: Int
    )

    private class ActiveLayerPlaybackCache(
        val layerIndex: Int,
        val moveCount: Int,
        val byTool: Map<Int, GpuBeadMesh>,
        val toolVertPrefix: Map<Int, IntArray>,
        val travelBuffer: FloatBuffer?,
        val travelVertPrefix: IntArray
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
        newShowTravelMoves: Boolean,
        newActiveLayerMoveLimit: Int,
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
        showTravelMoves = newShowTravelMoves
        activeLayerMoveLimit = newActiveLayerMoveLimit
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
            activeLayerCache = null
            gpuLayers = emptyList()
            if (gcodePreview != null) {
                gpuLayers = buildGpuLayersSafely(gcodePreview, MAX_GPU_BEAD_SEGMENTS)
            }
        }
    }

    private fun buildGpuLayersSafely(
        preview: GcodePreviewData,
        maxBeadSegments: Int
    ): List<GpuLayer> {
        return try {
            buildGpuLayers(preview, maxBeadSegments)
        } catch (oom: OutOfMemoryError) {
            Log.w("Forge3D", "OOM building GPU bead layers at $maxBeadSegments segs, retrying at 1/3 detail", oom)
            System.gc()
            try {
                buildGpuLayers(preview, (maxBeadSegments / 3).coerceAtLeast(25_000))
            } catch (t: Throwable) {
                Log.w("Forge3D", "Fallback GPU bead build failed", t)
                emptyList()
            }
        } catch (t: Throwable) {
            Log.w("Forge3D", "Failed building GPU bead layers", t)
            emptyList()
        }
    }

    private fun buildGpuLayers(
        preview: GcodePreviewData,
        maxBeadSegments: Int
    ): List<GpuLayer> {
        val totalSegs = preview.layers.sumOf { layer ->
            layer.segmentsByTool.values.sumOf { it.size / 6 }
        }
        val stride = StlUtils.computePreviewStride(totalSegs, maxBeadSegments)
        return preview.layers.map { layer ->
            val map = layer.segmentsByTool.mapValues { (_, arr) ->
                buildBeadMesh(arr, layer.layerHeight, stride)
            }
            val travelVerts = layer.travelSegments.size / 3
            val travelBuf = if (travelVerts > 0) toFloatBuffer(layer.travelSegments) else null
            GpuLayer(layer.layerIndex, layer.zHeight, map, travelBuf, travelVerts)
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.07f, 0.08f, 0.11f, 1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LEQUAL)

        flatProgram = compileProgram(FLAT_VS, FLAT_FS)
        litProgram = compileProgram(LIT_VS, LIT_FS)
        buildGridGeometry()
        buildNozzleGeometry()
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

        // 2. Draw either Pre-Slice 3D Models or Post-Slice Lit 3D Bead Toolpaths + Travel + Nozzle
        if (mode == ViewportMode.SLICED_LAYERS && gpuLayers.isNotEmpty()) {
            val topVisible = maxVisibleLayer.coerceIn(0, gpuLayers.last().layerIndex)
            val sourceLayer = gcodeRef?.layers?.getOrNull(topVisible)
            if (sourceLayer != null && activeLayerCache?.layerIndex != topVisible) {
                activeLayerCache = try {
                    buildActiveLayerCache(sourceLayer)
                } catch (t: Throwable) {
                    Log.w("Forge3D", "Skipping active-layer playback cache on low memory", t)
                    null
                }
            }
            val activeCache = activeLayerCache?.takeIf { it.layerIndex == topVisible }

            // Lower layers (full extrusion beads)
            for (layer in gpuLayers) {
                if (layer.layerIndex >= topVisible) break
                val stripe = if (layer.layerIndex % 2 == 0) 1.0f else 0.90f
                val depthFade = 0.78f + 0.22f * (layer.layerIndex.toFloat() / maxOf(1, topVisible).toFloat())
                val mult = stripe * depthFade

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

            // Active top layer (supports incremental move scrubbing & playback)
            val clampedMoveLimit = if (activeCache != null && activeCache.moveCount > 0) {
                activeLayerMoveLimit.coerceIn(0, activeCache.moveCount)
            } else {
                Int.MAX_VALUE
            }
            val activeBeads = if (activeCache != null && activeCache.moveCount > 0) {
                activeCache.byTool
            } else {
                gpuLayers[topVisible].byTool
            }
            for ((tool, beadMesh) in activeBeads) {
                val vertLimit = if (activeCache != null && activeCache.moveCount > 0) {
                    activeCache.toolVertPrefix[tool]?.getOrNull(clampedMoveLimit) ?: 0
                } else {
                    beadMesh.vertexCount
                }
                if (vertLimit <= 0) continue
                val baseCol = slotColors.getOrElse(tool) { floatArrayOf(1f, 0.42f, 0.21f, 1f) }
                val col = floatArrayOf(
                    (baseCol[0] * 1.18f).coerceIn(0.16f, 1f),
                    (baseCol[1] * 1.18f).coerceIn(0.16f, 1f),
                    (baseCol[2] * 1.18f).coerceIn(0.16f, 1f),
                    1f
                )
                drawLitBeadMesh(beadMesh, col, vertLimit)
            }

            // Toolhead travel lines (faint below, bright cyan on active layer)
            if (showTravelMoves) {
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

                GLES20.glLineWidth(1.0f)
                val lowerTravelColor = floatArrayOf(0.20f, 0.72f, 0.95f, 0.14f)
                for (layer in gpuLayers) {
                    if (layer.layerIndex >= topVisible) break
                    val buf = layer.travelBuffer
                    if (buf != null && layer.travelVertexCount > 0) {
                        drawLines(buf, layer.travelVertexCount, lowerTravelColor)
                    }
                }

                GLES20.glLineWidth(2.2f)
                val activeTravelColor = floatArrayOf(0.22f, 0.90f, 1.0f, 0.92f)
                if (activeCache != null && activeCache.moveCount > 0) {
                    val tVerts = activeCache.travelVertPrefix.getOrNull(clampedMoveLimit) ?: 0
                    val tBuf = activeCache.travelBuffer
                    if (tBuf != null && tVerts > 0) {
                        drawLines(tBuf, tVerts, activeTravelColor)
                    }
                } else {
                    val layer = gpuLayers[topVisible]
                    val tBuf = layer.travelBuffer
                    if (tBuf != null && layer.travelVertexCount > 0) {
                        drawLines(tBuf, layer.travelVertexCount, activeTravelColor)
                    }
                }
                GLES20.glDisable(GLES20.GL_BLEND)
            }

            // 3D Nozzle positioned at the current move on the active layer
            if (sourceLayer != null && sourceLayer.moveCount > 0) {
                val tip = sourceLayer.nozzleTipAt(clampedMoveLimit)
                if (tip != null) {
                    drawNozzleAt(tip[0], tip[1], tip[2], tip[3].toInt())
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
                drawLitMesh(mesh, col, modelMvpMatrix, rotationMatrix)
            }
        }
    }

    private fun drawNozzleAt(x: Float, y: Float, z: Float, toolhead: Int) {
        val tip = nozzleTipMesh ?: return
        val collar = nozzleCollarMesh ?: return
        Matrix.setIdentityM(nozzleModelMatrix, 0)
        Matrix.translateM(nozzleModelMatrix, 0, x, y, z)
        Matrix.multiplyMM(nozzleMvpMatrix, 0, mvpMatrix, 0, nozzleModelMatrix, 0)

        drawLitMesh(tip, floatArrayOf(0.95f, 0.76f, 0.28f, 1f), nozzleMvpMatrix, identityMatrix)
        val baseCol = slotColors.getOrElse(toolhead) { floatArrayOf(0.22f, 0.74f, 0.97f, 1f) }
        val collarCol = floatArrayOf(
            baseCol[0].coerceAtLeast(0.30f),
            baseCol[1].coerceAtLeast(0.30f),
            baseCol[2].coerceAtLeast(0.30f),
            1f
        )
        drawLitMesh(collar, collarCol, nozzleMvpMatrix, identityMatrix)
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

    private fun drawLitMesh(
        mesh: GpuMesh,
        color: FloatArray,
        mvp: FloatArray,
        rot: FloatArray
    ) {
        if (mesh.vertexCount <= 0) return
        GLES20.glUseProgram(litProgram)
        val posHandle = GLES20.glGetAttribLocation(litProgram, "aPos")
        val normHandle = GLES20.glGetAttribLocation(litProgram, "aNormal")
        val mvpHandle = GLES20.glGetUniformLocation(litProgram, "uMvp")
        val rotHandle = GLES20.glGetUniformLocation(litProgram, "uRot")
        val colHandle = GLES20.glGetUniformLocation(litProgram, "uColor")

        GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(rotHandle, 1, false, rot, 0)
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

    private fun drawLitBeadMesh(mesh: GpuBeadMesh, color: FloatArray, vertCount: Int = mesh.vertexCount) {
        val count = vertCount.coerceIn(0, mesh.vertexCount)
        if (count <= 0) return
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

        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, count)

        GLES20.glDisableVertexAttribArray(posHandle)
        GLES20.glDisableVertexAttribArray(normHandle)
    }

    private fun buildActiveLayerCache(layer: com.forge.creator5.slicer.GcodeLayerSegments): ActiveLayerPlaybackCache {
        val moveCount = layer.moveCount
        if (moveCount <= 0) {
            return ActiveLayerPlaybackCache(
                layerIndex = layer.layerIndex,
                moveCount = 0,
                byTool = emptyMap(),
                toolVertPrefix = emptyMap(),
                travelBuffer = null,
                travelVertPrefix = IntArray(1)
            )
        }
        val toolCounts = linkedMapOf<Int, Int>()
        var travelCount = 0
        for (m in 0 until moveCount) {
            val meta = layer.orderedMoveMeta[m]
            if (meta >= 0) {
                toolCounts[meta] = (toolCounts[meta] ?: 0) + 1
            } else {
                travelCount++
            }
        }
        val h = layer.layerHeight.coerceIn(0.08f, 0.35f)
        val toolBuffers = toolCounts.mapValues { (_, cnt) ->
            ByteBuffer.allocateDirect(cnt * 108 * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
        }
        val toolVertCount = toolCounts.keys.associateWith { 0 }.toMutableMap()
        val toolPrefix = toolCounts.keys.associateWith { IntArray(moveCount + 1) }

        val travelBuffer = if (travelCount > 0) {
            ByteBuffer.allocateDirect(travelCount * 6 * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
        } else {
            null
        }
        var travelVertCount = 0
        val travelPrefix = IntArray(moveCount + 1)

        for (m in 0 until moveCount) {
            val meta = layer.orderedMoveMeta[m]
            val base = m * 6
            val x1 = layer.orderedMoves[base]
            val y1 = layer.orderedMoves[base + 1]
            val z1 = layer.orderedMoves[base + 2]
            val x2 = layer.orderedMoves[base + 3]
            val y2 = layer.orderedMoves[base + 4]
            val z2 = layer.orderedMoves[base + 5]
            if (meta >= 0) {
                val buf = toolBuffers[meta]
                if (buf != null) {
                    val added = emitBeadSegment(buf, x1, y1, z1, x2, y2, z2, h)
                    toolVertCount[meta] = (toolVertCount[meta] ?: 0) + added
                }
            } else if (travelBuffer != null) {
                travelBuffer.put(x1); travelBuffer.put(y1); travelBuffer.put(z1)
                travelBuffer.put(x2); travelBuffer.put(y2); travelBuffer.put(z2)
                travelVertCount += 2
            }
            for ((tool, prefArr) in toolPrefix) {
                prefArr[m + 1] = toolVertCount[tool] ?: 0
            }
            travelPrefix[m + 1] = travelVertCount
        }

        val byTool = buildMap {
            for ((tool, buf) in toolBuffers) {
                val vCount = toolVertCount[tool] ?: 0
                if (vCount > 0) {
                    buf.limit(buf.position())
                    buf.position(0)
                    put(tool, GpuBeadMesh(buf, vCount))
                }
            }
        }
        if (travelBuffer != null && travelVertCount > 0) {
            travelBuffer.limit(travelBuffer.position())
            travelBuffer.position(0)
        }
        return ActiveLayerPlaybackCache(
            layerIndex = layer.layerIndex,
            moveCount = moveCount,
            byTool = byTool,
            toolVertPrefix = toolPrefix,
            travelBuffer = if (travelVertCount > 0) travelBuffer else null,
            travelVertPrefix = travelPrefix
        )
    }

    /**
     * Expands 2D-per-layer line segments `[x1, y1, z1, x2, y2, z2, ...]` directly into a
     * direct `FloatBuffer` chamfered 3D extruded filament bead (`GL_TRIANGLES`), with optional decimation [stride].
     */
    private fun buildBeadMesh(segments: FloatArray, layerHeight: Float, stride: Int = 1): GpuBeadMesh {
        val segCount = segments.size / 6
        if (segCount <= 0) {
            return GpuBeadMesh(toFloatBuffer(FloatArray(0)), 0)
        }
        val safeStride = stride.coerceAtLeast(1)
        val keptSegs = (segCount + safeStride - 1) / safeStride
        val h = layerHeight.coerceIn(0.08f, 0.35f)
        val buffer = ByteBuffer.allocateDirect(keptSegs * 108 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        var vertCount = 0
        var i = 0
        while (i < segCount) {
            val base = i * 6
            vertCount += emitBeadSegment(
                buf = buffer,
                x1 = segments[base], y1 = segments[base + 1], z1 = segments[base + 2],
                x2 = segments[base + 3], y2 = segments[base + 4], z2 = segments[base + 5],
                h = h
            )
            i += safeStride
        }

        buffer.limit(buffer.position())
        buffer.position(0)
        return GpuBeadMesh(buffer = buffer, vertexCount = vertCount)
    }

    private fun emitBeadSegment(
        buf: FloatBuffer,
        x1: Float, y1: Float, z1: Float,
        x2: Float, y2: Float, z2: Float,
        h: Float,
        hwTop: Float = 0.15f,
        hwBot: Float = 0.22f
    ): Int {
        val dx = x2 - x1
        val dy = y2 - y1
        val len = sqrt(dx * dx + dy * dy)
        if (len < 1e-4f) return 0

        fun emitVert(x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float) {
            buf.put(x); buf.put(y); buf.put(z)
            buf.put(nx); buf.put(ny); buf.put(nz)
        }

        fun emitQuad(
            ax: Float, ay: Float, az: Float,
            bx: Float, by: Float, bz: Float,
            cx: Float, cy: Float, cz: Float,
            ex: Float, ey: Float, ez: Float,
            nx: Float, ny: Float, nz: Float
        ) {
            emitVert(ax, ay, az, nx, ny, nz)
            emitVert(bx, by, bz, nx, ny, nz)
            emitVert(cx, cy, cz, nx, ny, nz)
            emitVert(ax, ay, az, nx, ny, nz)
            emitVert(cx, cy, cz, nx, ny, nz)
            emitVert(ex, ey, ez, nx, ny, nz)
        }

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

        emitQuad(tl1x, tl1y, zTop1, tr1x, tr1y, zTop1, tr2x, tr2y, zTop2, tl2x, tl2y, zTop2, 0f, 0f, 1f)
        val lnx = px * 0.89f; val lny = py * 0.89f
        emitQuad(bl1x, bl1y, zBot1, tl1x, tl1y, zTop1, tl2x, tl2y, zTop2, bl2x, bl2y, zBot2, lnx, lny, 0.45f)
        emitQuad(tr1x, tr1y, zTop1, br1x, br1y, zBot1, br2x, br2y, zBot2, tr2x, tr2y, zTop2, -lnx, -lny, 0.45f)
        return 18
    }

    private fun buildNozzleGeometry() {
        val sides = 12
        val coneHeight = 3.6f
        val coneRadius = 1.6f
        val collarTop = 8.5f
        val collarRadius = 2.5f

        val tipVerts = FloatArray(sides * 9)
        val tipNorms = FloatArray(sides * 9)
        val collarVerts = FloatArray(sides * 36)
        val collarNorms = FloatArray(sides * 36)
        var tv = 0
        var cv = 0

        fun addTri(
            vArr: FloatArray, nArr: FloatArray, start: Int,
            x1: Float, y1: Float, z1: Float,
            x2: Float, y2: Float, z2: Float,
            x3: Float, y3: Float, z3: Float,
            nx: Float, ny: Float, nz: Float
        ): Int {
            vArr[start] = x1; vArr[start + 1] = y1; vArr[start + 2] = z1
            vArr[start + 3] = x2; vArr[start + 4] = y2; vArr[start + 5] = z2
            vArr[start + 6] = x3; vArr[start + 7] = y3; vArr[start + 8] = z3
            for (k in 0 until 3) {
                nArr[start + k * 3] = nx
                nArr[start + k * 3 + 1] = ny
                nArr[start + k * 3 + 2] = nz
            }
            return start + 9
        }

        for (i in 0 until sides) {
            val a1 = (2.0 * Math.PI * i) / sides
            val a2 = (2.0 * Math.PI * (i + 1)) / sides
            val c1 = cos(a1).toFloat(); val s1 = sin(a1).toFloat()
            val c2 = cos(a2).toFloat(); val s2 = sin(a2).toFloat()
            val midA = (a1 + a2) * 0.5
            val mc = cos(midA).toFloat(); val ms = sin(midA).toFloat()

            // Tip cone (apex at 0,0,0 -> flare out to z = coneHeight)
            val ux = c2 * coneRadius; val uy = s2 * coneRadius
            val vx = c1 * coneRadius; val vy = s1 * coneRadius
            var nx = uy * coneHeight - coneHeight * vy
            var ny = coneHeight * vx - ux * coneHeight
            var nz = ux * vy - uy * vx
            val nMag = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
            nx /= nMag; ny /= nMag; nz /= nMag
            tv = addTri(
                tipVerts, tipNorms, tv,
                0f, 0f, 0f,
                vx, vy, coneHeight,
                ux, uy, coneHeight,
                nx, ny, nz
            )

            // Collar cylinder wall + caps
            val bx1 = c1 * collarRadius; val by1 = s1 * collarRadius
            val bx2 = c2 * collarRadius; val by2 = s2 * collarRadius
            cv = addTri(
                collarVerts, collarNorms, cv,
                bx1, by1, coneHeight,
                bx2, by2, coneHeight,
                bx2, by2, collarTop,
                mc, ms, 0f
            )
            cv = addTri(
                collarVerts, collarNorms, cv,
                bx1, by1, coneHeight,
                bx2, by2, collarTop,
                bx1, by1, collarTop,
                mc, ms, 0f
            )
            cv = addTri(
                collarVerts, collarNorms, cv,
                0f, 0f, collarTop,
                bx1, by1, collarTop,
                bx2, by2, collarTop,
                0f, 0f, 1f
            )
            cv = addTri(
                collarVerts, collarNorms, cv,
                0f, 0f, coneHeight,
                bx2, by2, coneHeight,
                bx1, by1, coneHeight,
                0f, 0f, -1f
            )
        }

        nozzleTipMesh = GpuMesh(toFloatBuffer(tipVerts), toFloatBuffer(tipNorms), tv / 3, 0)
        nozzleCollarMesh = GpuMesh(toFloatBuffer(collarVerts), toFloatBuffer(collarNorms), cv / 3, 0)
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
        val perPartBudget = (200_000 / maxOf(1, parts.size)).coerceIn(25_000, 200_000)

        return parts.mapNotNull { part ->
            loadStlToGpuSafely(part.stlFile, part.toolhead, offsetX, offsetY, offsetZ, perPartBudget)
        }
    }

    private fun loadStlToGpuSafely(
        file: File,
        toolhead: Int,
        ox: Float,
        oy: Float,
        oz: Float,
        maxTriangles: Int
    ): GpuMesh? {
        return try {
            loadStlToGpu(file, toolhead, ox, oy, oz, maxTriangles)
        } catch (oom: OutOfMemoryError) {
            Log.w("Forge3D", "OOM loading ${file.name} at $maxTriangles tris, retrying at lower detail", oom)
            System.gc()
            try {
                loadStlToGpu(file, toolhead, ox, oy, oz, maxOf(10_000, maxTriangles / 4))
            } catch (t: Throwable) {
                Log.w("Forge3D", "Fallback GPU load failed for ${file.name}", t)
                null
            }
        } catch (t: Throwable) {
            Log.w("Forge3D", "Failed to load ${file.name} to GPU", t)
            null
        }
    }

    private fun loadStlToGpu(
        file: File,
        toolhead: Int,
        ox: Float,
        oy: Float,
        oz: Float,
        maxTriangles: Int = 200_000
    ): GpuMesh? {
        val summary = StlUtils.inspect(file)
        if (summary.triangleCount <= 0) return null

        val stride = StlUtils.computePreviewStride(summary.triangleCount, maxTriangles)
        val kept = ((summary.triangleCount + stride - 1) / stride).coerceAtLeast(1)

        val vertexBuf = ByteBuffer.allocateDirect(kept * 9 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        val normalBuf = ByteBuffer.allocateDirect(kept * 9 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        var validSeen = 0
        var emittedTris = 0

        fun pushTriangle(
            ax: Float, ay: Float, az: Float,
            bx: Float, by: Float, bz: Float,
            cx: Float, cy: Float, cz: Float
        ) {
            if (!ax.isFinite() || !ay.isFinite() || !az.isFinite() ||
                !bx.isFinite() || !by.isFinite() || !bz.isFinite() ||
                !cx.isFinite() || !cy.isFinite() || !cz.isFinite()
            ) {
                return
            }
            if ((validSeen++ % stride) != 0 || emittedTris >= kept) return

            val x1 = ax + ox; val y1 = ay + oy; val z1 = az + oz
            val x2 = bx + ox; val y2 = by + oy; val z2 = bz + oz
            val x3 = cx + ox; val y3 = cy + oy; val z3 = cz + oz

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

            vertexBuf.put(x1); vertexBuf.put(y1); vertexBuf.put(z1)
            vertexBuf.put(x2); vertexBuf.put(y2); vertexBuf.put(z2)
            vertexBuf.put(x3); vertexBuf.put(y3); vertexBuf.put(z3)
            for (k in 0 until 3) {
                normalBuf.put(fnx); normalBuf.put(fny); normalBuf.put(fnz)
            }
            emittedTris++
        }

        if (summary.isBinary) {
            val len = file.length()
            val header = ByteArray(84)
            FileInputStream(file).use { input ->
                var read = 0
                while (read < 84) {
                    val r = input.read(header, read, 84 - read)
                    if (r <= 0) break
                    read += r
                }
            }
            val rawHeaderCount = ByteBuffer.wrap(header, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val availTris = ((len - 84L) / 50L).coerceAtLeast(0L)
            val recordCount = minOf(rawHeaderCount, availTris).toInt()
            val triBuf = ByteArray(50)
            val bb = ByteBuffer.wrap(triBuf).order(ByteOrder.LITTLE_ENDIAN)

            BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
                StlUtils.skipFully(input, 84L)
                for (i in 0 until recordCount) {
                    var readTotal = 0
                    while (readTotal < 50) {
                        val r = input.read(triBuf, readTotal, 50 - readTotal)
                        if (r <= 0) break
                        readTotal += r
                    }
                    if (readTotal == 50) {
                        pushTriangle(
                            bb.getFloat(12), bb.getFloat(16), bb.getFloat(20),
                            bb.getFloat(24), bb.getFloat(28), bb.getFloat(32),
                            bb.getFloat(36), bb.getFloat(40), bb.getFloat(44)
                        )
                    }
                }
            }
        } else {
            val tri = FloatArray(9)
            var tIdx = 0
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
                            tri[tIdx++] = x
                            tri[tIdx++] = y
                            tri[tIdx++] = z
                            if (tIdx == 9) {
                                pushTriangle(
                                    tri[0], tri[1], tri[2],
                                    tri[3], tri[4], tri[5],
                                    tri[6], tri[7], tri[8]
                                )
                                tIdx = 0
                            }
                        }
                    }
                }
            }
        }

        if (emittedTris <= 0) return null
        vertexBuf.position(0)
        normalBuf.position(0)
        return GpuMesh(
            vertexBuffer = vertexBuf,
            normalBuffer = normalBuf,
            vertexCount = emittedTris * 3,
            toolhead = toolhead
        )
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
        private const val MAX_GPU_BEAD_SEGMENTS = 140_000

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
