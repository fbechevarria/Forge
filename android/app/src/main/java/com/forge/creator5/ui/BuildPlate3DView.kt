package com.forge.creator5.ui

import android.content.Context
import android.opengl.GLES30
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
import com.forge.creator5.slicer.GcodeLayerSegments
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
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class ViewportMode {
    MODEL_3D,
    SLICED_LAYERS
}

/**
 * Interactive OpenGL ES 3.0 3D Build Plate (256 x 256 x 256 mm) for the FlashForge Creator 5.
 * - GPU VBO storage (`GL_STATIC_DRAW`) keeps large meshes and G-code out of the Java heap
 * - Hardware instanced filament beads (`glDrawArraysInstanced`, 24 bytes/segment vs 432 bytes/segment)
 * - 24-bit depth buffer, 3-point studio lighting, active-layer move scrubbing & animated 3D nozzle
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
    partPreviewColors: Map<String, Color> = emptyMap(),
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
                partPreviewColors = partPreviewColors,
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
        setEGLContextClientVersion(3)
        // Request 4x MSAA + 24-bit depth buffer (with automatic fallback) to eliminate sub-pixel grain
        setEGLConfigChooser(createMsaaConfigChooser())
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private fun createMsaaConfigChooser(): EGLConfigChooser = EGLConfigChooser { egl, display ->
        val numConfigs = IntArray(1)
        val candidates = listOf(
            intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 24,
                EGL10.EGL_RENDERABLE_TYPE, 4,
                EGL10.EGL_SAMPLE_BUFFERS, 1,
                EGL10.EGL_SAMPLES, 4,
                EGL10.EGL_NONE
            ),
            intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 24,
                EGL10.EGL_RENDERABLE_TYPE, 4,
                EGL10.EGL_SAMPLE_BUFFERS, 1,
                EGL10.EGL_SAMPLES, 2,
                EGL10.EGL_NONE
            ),
            intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 24,
                EGL10.EGL_RENDERABLE_TYPE, 4,
                EGL10.EGL_NONE
            )
        )
        for (spec in candidates) {
            val configs = arrayOfNulls<EGLConfig>(1)
            if (egl.eglChooseConfig(display, spec, configs, 1, numConfigs) &&
                numConfigs[0] > 0 && configs[0] != null
            ) {
                return@EGLConfigChooser configs[0]
            }
        }
        throw IllegalStateException("No compatible EGLConfig found for Forge 3D viewport")
    }

    fun updateScene(
        parts: List<MeshPart>,
        slotColors: List<Color>,
        partPreviewColors: Map<String, Color>,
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
                newPartColors = partPreviewColors,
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

    private var glReady = false
    private var mode = ViewportMode.MODEL_3D
    private var maxVisibleLayer = Int.MAX_VALUE
    private var showTravelMoves = true
    private var activeLayerMoveLimit = Int.MAX_VALUE
    private var slotColors: List<FloatArray> = defaultToolColors()
    private var partColorOverrides: Map<String, FloatArray> = emptyMap()
    private var transform = PartTransform()
    private var combinedRawBounds: BoundingBox? = null

    private var meshSignature = ""
    private var pendingParts: List<MeshPart> = emptyList()
    private var meshesDirty = false
    private var loadedMeshes: List<GpuMesh> = emptyList()

    private var gcodeRef: GcodePreviewData? = null
    private var gcodeDirty = false
    private var gcodeCenter: FloatArray? = null
    private var gpuLayers: List<GpuLayer> = emptyList()
    private var activeLayerCache: ActiveLayerPlaybackCache? = null

    private var unitBeadVboId = 0
    private var nozzleTipMesh: GpuMesh? = null
    private var nozzleCollarMesh: GpuMesh? = null

    private var gridVboId = 0
    private var gridVertexCount = 0
    private var rulerVboId = 0
    private var rulerVertexCount = 0
    private var axisXVboId = 0
    private var axisXVertexCount = 0
    private var axisYVboId = 0
    private var axisYVertexCount = 0
    private var axisZVboId = 0
    private var axisZVertexCount = 0

    private var litProgram = 0
    private var flatProgram = 0
    private var instancedBeadProgram = 0
    private var flatMvpLoc = -1
    private var flatColorLoc = -1
    private var litMvpLoc = -1
    private var litRotLoc = -1
    private var litColorLoc = -1
    private var beadMvpLoc = -1
    private var beadLayerHeightLoc = -1
    private var beadColorLoc = -1

    private var stagingByteBuf: ByteBuffer? = null
    private var stagingFloatBuf: FloatBuffer? = null
    private val vboScratch = IntArray(1)

    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val rotationMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val modelMvpMatrix = FloatArray(16)
    private val nozzleModelMatrix = FloatArray(16)
    private val nozzleMvpMatrix = FloatArray(16)

    /** Interleaved [x, y, z, nx, ny, nz] in GPU VBO (stride 24 bytes). */
    private class GpuMesh(
        val vboId: Int,
        val vertexCount: Int,
        var toolhead: Int,
        val partId: String = ""
    )

    /** Per-segment instance records [x1, y1, z1, x2, y2, z2] in GPU VBO (stride 24 bytes). */
    private class GpuInstancedBeadVbo(
        val vboId: Int,
        val instanceCount: Int
    )

    private class GpuLayer(
        val layerIndex: Int,
        val zHeight: Float,
        val layerHeight: Float,
        val byTool: Map<Int, GpuInstancedBeadVbo>,
        val travelVboId: Int,
        val travelVertexCount: Int
    )

    private class ActiveLayerPlaybackCache(
        val layerIndex: Int,
        val moveCount: Int,
        val layerHeight: Float,
        val byTool: Map<Int, GpuInstancedBeadVbo>,
        val toolSegPrefix: Map<Int, IntArray>,
        val travelVboId: Int,
        val travelVertPrefix: IntArray
    )

    fun orbitBy(dAzimuth: Float, dElevation: Float) {
        azimuthDeg = (azimuthDeg - dAzimuth + 360f) % 360f
        elevationDeg = (elevationDeg + dElevation + 360f) % 360f
    }

    fun zoomBy(factor: Float) {
        distance = (distance * factor).coerceIn(35f, 750f)
    }

    fun setScene(
        parts: List<MeshPart>,
        colors: List<Color>,
        newPartColors: Map<String, Color>,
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
        partColorOverrides = newPartColors.mapValues { (_, c) ->
            floatArrayOf(
                c.red.coerceAtLeast(0.24f),
                c.green.coerceAtLeast(0.24f),
                c.blue.coerceAtLeast(0.26f),
                1f
            )
        }

        val renderableParts = parts.filterNot { it.isNegativePart }
        val sig = renderableParts.joinToString("|") { "${it.id}:${it.stlFile.absolutePath}:${it.stlFile.length()}" }
        if (sig != meshSignature) {
            meshSignature = sig
            pendingParts = renderableParts
            meshesDirty = true
            combinedRawBounds = if (renderableParts.isEmpty()) null else BoundingBox(
                minX = renderableParts.minOf { it.bounds.minX },
                minY = renderableParts.minOf { it.bounds.minY },
                minZ = renderableParts.minOf { it.bounds.minZ },
                maxX = renderableParts.maxOf { it.bounds.maxX },
                maxY = renderableParts.maxOf { it.bounds.maxY },
                maxZ = renderableParts.maxOf { it.bounds.maxZ }
            )
            // Auto-frame camera to fit the newly loaded model cleanly
            combinedRawBounds?.let { b ->
                val maxDim = maxOf(b.sizeX, b.sizeY, b.sizeZ, 25f)
                distance = (maxDim * 2.4f).coerceIn(70f, 420f)
                targetZ = (b.sizeZ * 0.45f).coerceIn(8f, 128f)
            }
        } else {
            pendingParts = renderableParts
            renderableParts.forEachIndexed { i, p ->
                loadedMeshes.getOrNull(i)?.toolhead = p.toolhead
            }
        }

        if (gcodePreview !== gcodeRef) {
            gcodeRef = gcodePreview
            gcodeCenter = computeGcodeCenter(gcodePreview)
            gcodeDirty = true
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.07f, 0.08f, 0.11f, 1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)

        // New EGL context invalidates any previous VBO names
        unitBeadVboId = 0
        gridVboId = 0
        rulerVboId = 0
        axisXVboId = 0
        axisYVboId = 0
        axisZVboId = 0
        nozzleTipMesh = null
        nozzleCollarMesh = null
        loadedMeshes = emptyList()
        gpuLayers = emptyList()
        activeLayerCache = null

        flatProgram = compileProgram(FLAT_VS, FLAT_FS)
        flatMvpLoc = GLES30.glGetUniformLocation(flatProgram, "uMvp")
        flatColorLoc = GLES30.glGetUniformLocation(flatProgram, "uColor")

        litProgram = compileProgram(LIT_VS, LIT_FS)
        litMvpLoc = GLES30.glGetUniformLocation(litProgram, "uMvp")
        litRotLoc = GLES30.glGetUniformLocation(litProgram, "uRot")
        litColorLoc = GLES30.glGetUniformLocation(litProgram, "uColor")

        instancedBeadProgram = compileProgram(INSTANCED_BEAD_VS, LIT_FS)
        beadMvpLoc = GLES30.glGetUniformLocation(instancedBeadProgram, "uMvp")
        beadLayerHeightLoc = GLES30.glGetUniformLocation(instancedBeadProgram, "uLayerHeight")
        beadColorLoc = GLES30.glGetUniformLocation(instancedBeadProgram, "uColor")

        buildUnitBeadGeometry()
        buildGridGeometry()
        buildRulerGeometry()
        buildAxisArrowsGeometry()
        buildNozzleGeometry()

        glReady = true
        gridDirty = false
        if (pendingParts.isNotEmpty()) meshesDirty = true
        if (gcodeRef != null) gcodeDirty = true
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        val aspect = width.toFloat() / maxOf(1, height).toFloat()
        Matrix.perspectiveM(projMatrix, 0, 42f, aspect, 5f, 1500f)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (!glReady) return

        if (gridDirty) {
            buildGridGeometry()
            buildRulerGeometry()
            gridDirty = false
        }
        if (meshesDirty) {
            deleteGpuMeshes()
            loadedMeshes = buildCenteredGpuMeshes(pendingParts)
            meshesDirty = false
            trimStagingBuffer()
        }
        if (gcodeDirty) {
            deleteActiveLayerCache()
            deleteGpuLayers()
            val preview = gcodeRef
            gpuLayers = if (preview != null) {
                try {
                    preview.layers.map { layer ->
                        val map = buildMap {
                            for ((tool, arr) in layer.segmentsByTool) {
                                val instCount = arr.size / 6
                                if (instCount > 0) {
                                    val vboId = uploadFloatArrayToVbo(arr, instCount * 6)
                                    if (vboId != 0) put(tool, GpuInstancedBeadVbo(vboId, instCount))
                                }
                            }
                        }
                        val travelVerts = layer.travelSegments.size / 3
                        val travelVbo = if (travelVerts > 0) {
                            uploadFloatArrayToVbo(layer.travelSegments, travelVerts * 3)
                        } else {
                            0
                        }
                        GpuLayer(layer.layerIndex, layer.zHeight, layer.layerHeight, map, travelVbo, travelVerts)
                    }
                } catch (t: Throwable) {
                    Log.w("Forge3D", "Failed uploading GLES3 instanced layers", t)
                    deleteGpuLayers()
                    emptyList()
                }
            } else {
                emptyList()
            }
            gcodeDirty = false
            trimStagingBuffer()
        }

        val halfBedX = bedWidth / 2f
        val halfBedY = bedDepth / 2f
        val (orbitX, orbitY, orbitZ) = computeOrbitTarget(halfBedX, halfBedY)

        val azRad = Math.toRadians(azimuthDeg.toDouble())
        val elRad = Math.toRadians(elevationDeg.toDouble())
        val cosEl = cos(elRad).toFloat()
        val sinEl = sin(elRad).toFloat()
        val upZ = if (cosEl >= 0f) 1f else -1f
        val camX = orbitX + (distance * cosEl * sin(azRad).toFloat())
        val camY = orbitY - (distance * cosEl * cos(azRad).toFloat())
        val camZ = orbitZ + (distance * sinEl)

        Matrix.setLookAtM(
            viewMatrix, 0,
            camX, camY, camZ,
            orbitX, orbitY, orbitZ,
            0f, 0f, upZ
        )
        Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)

        // 1. Draw build plate grid, edge millimeter rulers, and bottom-left XYZ axis arrows
        GLES30.glLineWidth(1.5f)
        drawLinesVbo(gridVboId, gridVertexCount, floatArrayOf(0.22f, 0.26f, 0.34f, 1f))
        GLES30.glLineWidth(2.0f)
        drawLinesVbo(rulerVboId, rulerVertexCount, floatArrayOf(0.56f, 0.64f, 0.76f, 1f))
        GLES30.glLineWidth(3.5f)
        drawLinesVbo(axisXVboId, axisXVertexCount, floatArrayOf(0.96f, 0.28f, 0.28f, 1f))
        drawLinesVbo(axisYVboId, axisYVertexCount, floatArrayOf(0.28f, 0.88f, 0.45f, 1f))
        drawLinesVbo(axisZVboId, axisZVertexCount, floatArrayOf(0.32f, 0.64f, 1.00f, 1f))

        // 2. Draw either Pre-Slice 3D Models or Post-Slice Hardware-Instanced 3D Bead Toolpaths + Nozzle
        if (mode == ViewportMode.SLICED_LAYERS && gpuLayers.isNotEmpty()) {
            val topVisible = maxVisibleLayer.coerceIn(0, gpuLayers.last().layerIndex)
            val sourceLayer = gcodeRef?.layers?.getOrNull(topVisible)
            if (sourceLayer != null && activeLayerCache?.layerIndex != topVisible) {
                deleteActiveLayerCache()
                activeLayerCache = try {
                    buildActiveLayerCache(sourceLayer)
                } catch (t: Throwable) {
                    Log.w("Forge3D", "Skipping active-layer playback cache on low memory", t)
                    null
                }
                trimStagingBuffer()
            }
            val activeCache = activeLayerCache?.takeIf { it.layerIndex == topVisible }

            // Lower layers (hardware-instanced full extrusion beads)
            for (layer in gpuLayers) {
                if (layer.layerIndex >= topVisible) break
                val stripe = if (layer.layerIndex % 2 == 0) 1.0f else 0.90f
                val depthFade = 0.78f + 0.22f * (layer.layerIndex.toFloat() / maxOf(1, topVisible).toFloat())
                val mult = stripe * depthFade

                for ((tool, beadVbo) in layer.byTool) {
                    val baseCol = slotColors.getOrElse(tool) { floatArrayOf(1f, 0.42f, 0.21f, 1f) }
                    val col = floatArrayOf(
                        (baseCol[0] * mult).coerceIn(0.16f, 1f),
                        (baseCol[1] * mult).coerceIn(0.16f, 1f),
                        (baseCol[2] * mult).coerceIn(0.16f, 1f),
                        1f
                    )
                    drawInstancedBeads(beadVbo, layer.layerHeight, col)
                }
            }

            // Active top layer (supports incremental move scrubbing & playback)
            val clampedMoveLimit = if (activeCache != null && activeCache.moveCount > 0) {
                activeLayerMoveLimit.coerceIn(0, activeCache.moveCount)
            } else {
                Int.MAX_VALUE
            }
            val topLayer = gpuLayers[topVisible]
            val activeBeads = if (activeCache != null && activeCache.moveCount > 0) {
                activeCache.byTool
            } else {
                topLayer.byTool
            }
            val activeLayerHeight = activeCache?.layerHeight ?: topLayer.layerHeight
            for ((tool, beadVbo) in activeBeads) {
                val segLimit = if (activeCache != null && activeCache.moveCount > 0) {
                    activeCache.toolSegPrefix[tool]?.getOrNull(clampedMoveLimit) ?: 0
                } else {
                    beadVbo.instanceCount
                }
                if (segLimit <= 0) continue
                val baseCol = slotColors.getOrElse(tool) { floatArrayOf(1f, 0.42f, 0.21f, 1f) }
                val col = floatArrayOf(
                    (baseCol[0] * 1.18f).coerceIn(0.16f, 1f),
                    (baseCol[1] * 1.18f).coerceIn(0.16f, 1f),
                    (baseCol[2] * 1.18f).coerceIn(0.16f, 1f),
                    1f
                )
                drawInstancedBeads(beadVbo, activeLayerHeight, col, segLimit)
            }

            // Toolhead travel lines on active top layer
            if (showTravelMoves) {
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                GLES30.glLineWidth(2.2f)
                val activeTravelColor = floatArrayOf(0.22f, 0.90f, 1.0f, 0.92f)
                if (activeCache != null && activeCache.moveCount > 0) {
                    val tVerts = activeCache.travelVertPrefix.getOrNull(clampedMoveLimit) ?: 0
                    if (activeCache.travelVboId != 0 && tVerts > 0) {
                        drawLinesVbo(activeCache.travelVboId, tVerts, activeTravelColor)
                    }
                } else if (topLayer.travelVboId != 0 && topLayer.travelVertexCount > 0) {
                    drawLinesVbo(topLayer.travelVboId, topLayer.travelVertexCount, activeTravelColor)
                }
                GLES30.glDisable(GLES30.GL_BLEND)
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
                val col = partColorOverrides[mesh.partId]
                    ?: slotColors.getOrElse(mesh.toolhead) { floatArrayOf(1f, 0.42f, 0.21f, 1f) }
                drawLitVboMesh(mesh, col, modelMvpMatrix, rotationMatrix)
            }
        }
    }

    private fun drawNozzleAt(x: Float, y: Float, z: Float, toolhead: Int) {
        val tip = nozzleTipMesh ?: return
        val collar = nozzleCollarMesh ?: return
        Matrix.setIdentityM(nozzleModelMatrix, 0)
        Matrix.translateM(nozzleModelMatrix, 0, x, y, z)
        Matrix.multiplyMM(nozzleMvpMatrix, 0, mvpMatrix, 0, nozzleModelMatrix, 0)

        drawLitVboMesh(tip, floatArrayOf(0.95f, 0.76f, 0.28f, 1f), nozzleMvpMatrix, identityMatrix)
        val baseCol = slotColors.getOrElse(toolhead) { floatArrayOf(0.22f, 0.74f, 0.97f, 1f) }
        val collarCol = floatArrayOf(
            baseCol[0].coerceAtLeast(0.30f),
            baseCol[1].coerceAtLeast(0.30f),
            baseCol[2].coerceAtLeast(0.30f),
            1f
        )
        drawLitVboMesh(collar, collarCol, nozzleMvpMatrix, identityMatrix)
    }

    private fun drawLinesVbo(vboId: Int, vertexCount: Int, color: FloatArray) {
        if (vboId == 0 || vertexCount <= 0 || flatProgram == 0) return
        GLES30.glUseProgram(flatProgram)
        GLES30.glUniformMatrix4fv(flatMvpLoc, 1, false, mvpMatrix, 0)
        GLES30.glUniform4fv(flatColorLoc, 1, color, 0)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, 0)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, vertexCount)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun drawLitVboMesh(
        mesh: GpuMesh,
        color: FloatArray,
        mvp: FloatArray,
        rot: FloatArray
    ) {
        if (mesh.vboId == 0 || mesh.vertexCount <= 0 || litProgram == 0) return
        GLES30.glUseProgram(litProgram)
        GLES30.glUniformMatrix4fv(litMvpLoc, 1, false, mvp, 0)
        GLES30.glUniformMatrix4fv(litRotLoc, 1, false, rot, 0)
        GLES30.glUniform4fv(litColorLoc, 1, color, 0)

        val strideBytes = 6 * 4
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, mesh.vboId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, strideBytes, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, strideBytes, 12)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, mesh.vertexCount)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun drawInstancedBeads(
        beadVbo: GpuInstancedBeadVbo,
        layerHeight: Float,
        color: FloatArray,
        instanceLimit: Int = beadVbo.instanceCount
    ) {
        val count = instanceLimit.coerceIn(0, beadVbo.instanceCount)
        if (unitBeadVboId == 0 || beadVbo.vboId == 0 || count <= 0 || instancedBeadProgram == 0) return

        GLES30.glUseProgram(instancedBeadProgram)
        GLES30.glUniformMatrix4fv(beadMvpLoc, 1, false, mvpMatrix, 0)
        GLES30.glUniform1f(beadLayerHeightLoc, layerHeight.coerceIn(0.08f, 0.35f))
        GLES30.glUniform4fv(beadColorLoc, 1, color, 0)

        val unitStride = 6 * 4
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, unitBeadVboId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, unitStride, 0)
        GLES30.glVertexAttribDivisor(0, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, unitStride, 12)
        GLES30.glVertexAttribDivisor(1, 0)

        val instStride = 6 * 4
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, beadVbo.vboId)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 3, GLES30.GL_FLOAT, false, instStride, 0)
        GLES30.glVertexAttribDivisor(2, 1)
        GLES30.glEnableVertexAttribArray(3)
        GLES30.glVertexAttribPointer(3, 3, GLES30.GL_FLOAT, false, instStride, 12)
        GLES30.glVertexAttribDivisor(3, 1)

        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, UNIT_BEAD_VERTEX_COUNT, count)

        GLES30.glVertexAttribDivisor(2, 0)
        GLES30.glVertexAttribDivisor(3, 0)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glDisableVertexAttribArray(2)
        GLES30.glDisableVertexAttribArray(3)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun buildActiveLayerCache(layer: GcodeLayerSegments): ActiveLayerPlaybackCache {
        val moveCount = layer.moveCount
        if (moveCount <= 0) {
            return ActiveLayerPlaybackCache(
                layerIndex = layer.layerIndex,
                moveCount = 0,
                layerHeight = layer.layerHeight,
                byTool = emptyMap(),
                toolSegPrefix = emptyMap(),
                travelVboId = 0,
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
        val toolArrays = toolCounts.mapValues { (_, cnt) -> FloatArray(cnt * 6) }
        val toolSegOut = toolCounts.keys.associateWith { 0 }.toMutableMap()
        val toolPrefix = toolCounts.keys.associateWith { IntArray(moveCount + 1) }

        val travelArray = FloatArray(travelCount * 6)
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
                val arr = toolArrays[meta]
                if (arr != null) {
                    val idx = toolSegOut[meta] ?: 0
                    val o = idx * 6
                    arr[o] = x1; arr[o + 1] = y1; arr[o + 2] = z1
                    arr[o + 3] = x2; arr[o + 4] = y2; arr[o + 5] = z2
                    toolSegOut[meta] = idx + 1
                }
            } else {
                val o = (travelVertCount / 2) * 6
                travelArray[o] = x1; travelArray[o + 1] = y1; travelArray[o + 2] = z1
                travelArray[o + 3] = x2; travelArray[o + 4] = y2; travelArray[o + 5] = z2
                travelVertCount += 2
            }
            for ((tool, prefArr) in toolPrefix) {
                prefArr[m + 1] = toolSegOut[tool] ?: 0
            }
            travelPrefix[m + 1] = travelVertCount
        }

        val byTool = buildMap {
            for ((tool, arr) in toolArrays) {
                val segs = toolSegOut[tool] ?: 0
                if (segs > 0) {
                    val vbo = uploadFloatArrayToVbo(arr, segs * 6)
                    if (vbo != 0) put(tool, GpuInstancedBeadVbo(vbo, segs))
                }
            }
        }
        val travelVbo = if (travelVertCount > 0) uploadFloatArrayToVbo(travelArray, travelVertCount * 3) else 0
        return ActiveLayerPlaybackCache(
            layerIndex = layer.layerIndex,
            moveCount = moveCount,
            layerHeight = layer.layerHeight,
            byTool = byTool,
            toolSegPrefix = toolPrefix,
            travelVboId = travelVbo,
            travelVertPrefix = travelPrefix
        )
    }

    /**
     * Builds the single shared 18-vertex unit bead template:
     * `x` in `[-hwBot..+hwBot]`, `y` in `[0..1]` along segment, `z` in `[-1..0]` scaled by `uLayerHeight`.
     */
    private fun buildUnitBeadGeometry() {
        val hwTop = 0.15f
        val hwBot = 0.22f
        val floats = FloatArray(UNIT_BEAD_VERTEX_COUNT * 6)
        var out = 0

        fun emitVert(x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float) {
            floats[out++] = x; floats[out++] = y; floats[out++] = z
            floats[out++] = nx; floats[out++] = ny; floats[out++] = nz
        }

        fun emitQuad(
            ax: Float, ay: Float, az: Float,
            bx: Float, by: Float, bz: Float,
            cx: Float, cy: Float, cz: Float,
            dx: Float, dy: Float, dz: Float,
            nx: Float, ny: Float, nz: Float
        ) {
            emitVert(ax, ay, az, nx, ny, nz)
            emitVert(bx, by, bz, nx, ny, nz)
            emitVert(cx, cy, cz, nx, ny, nz)
            emitVert(ax, ay, az, nx, ny, nz)
            emitVert(cx, cy, cz, nx, ny, nz)
            emitVert(dx, dy, dz, nx, ny, nz)
        }

        // Top face
        emitQuad(
            -hwTop, 0f, 0f,
            hwTop, 0f, 0f,
            hwTop, 1f, 0f,
            -hwTop, 1f, 0f,
            0f, 0f, 1f
        )
        // Left beveled wall
        emitQuad(
            -hwBot, 0f, -1f,
            -hwTop, 0f, 0f,
            -hwTop, 1f, 0f,
            -hwBot, 1f, -1f,
            -0.89f, 0f, 0.45f
        )
        // Right beveled wall
        emitQuad(
            hwTop, 0f, 0f,
            hwBot, 0f, -1f,
            hwBot, 1f, -1f,
            hwTop, 1f, 0f,
            0.89f, 0f, 0.45f
        )

        unitBeadVboId = uploadFloatArrayToVbo(floats, out)
    }

    private fun buildNozzleGeometry() {
        val sides = 12
        val coneHeight = 3.6f
        val coneRadius = 1.6f
        val collarTop = 8.5f
        val collarRadius = 2.5f

        val tipInterleaved = FloatArray(sides * 18) // 3 verts * 6 floats per tri
        val collarInterleaved = FloatArray(sides * 4 * 18)
        var tv = 0
        var cv = 0

        fun addTri(
            arr: FloatArray, start: Int,
            x1: Float, y1: Float, z1: Float,
            x2: Float, y2: Float, z2: Float,
            x3: Float, y3: Float, z3: Float,
            nx: Float, ny: Float, nz: Float
        ): Int {
            var p = start
            arr[p++] = x1; arr[p++] = y1; arr[p++] = z1; arr[p++] = nx; arr[p++] = ny; arr[p++] = nz
            arr[p++] = x2; arr[p++] = y2; arr[p++] = z2; arr[p++] = nx; arr[p++] = ny; arr[p++] = nz
            arr[p++] = x3; arr[p++] = y3; arr[p++] = z3; arr[p++] = nx; arr[p++] = ny; arr[p++] = nz
            return p
        }

        for (i in 0 until sides) {
            val a1 = (2.0 * Math.PI * i) / sides
            val a2 = (2.0 * Math.PI * (i + 1)) / sides
            val c1 = cos(a1).toFloat(); val s1 = sin(a1).toFloat()
            val c2 = cos(a2).toFloat(); val s2 = sin(a2).toFloat()
            val midA = (a1 + a2) * 0.5
            val mc = cos(midA).toFloat(); val ms = sin(midA).toFloat()

            val ux = c2 * coneRadius; val uy = s2 * coneRadius
            val vx = c1 * coneRadius; val vy = s1 * coneRadius
            var nx = uy * coneHeight - coneHeight * vy
            var ny = coneHeight * vx - ux * coneHeight
            var nz = ux * vy - uy * vx
            val nMag = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
            nx /= nMag; ny /= nMag; nz /= nMag
            tv = addTri(
                tipInterleaved, tv,
                0f, 0f, 0f,
                vx, vy, coneHeight,
                ux, uy, coneHeight,
                nx, ny, nz
            )

            val bx1 = c1 * collarRadius; val by1 = s1 * collarRadius
            val bx2 = c2 * collarRadius; val by2 = s2 * collarRadius
            cv = addTri(collarInterleaved, cv, bx1, by1, coneHeight, bx2, by2, coneHeight, bx2, by2, collarTop, mc, ms, 0f)
            cv = addTri(collarInterleaved, cv, bx1, by1, coneHeight, bx2, by2, collarTop, bx1, by1, collarTop, mc, ms, 0f)
            cv = addTri(collarInterleaved, cv, 0f, 0f, collarTop, bx1, by1, collarTop, bx2, by2, collarTop, 0f, 0f, 1f)
            cv = addTri(collarInterleaved, cv, 0f, 0f, coneHeight, bx2, by2, coneHeight, bx1, by1, coneHeight, 0f, 0f, -1f)
        }

        nozzleTipMesh = GpuMesh(uploadFloatArrayToVbo(tipInterleaved, tv), tv / 6, 0)
        nozzleCollarMesh = GpuMesh(uploadFloatArrayToVbo(collarInterleaved, cv), cv / 6, 0)
    }

    private fun buildGridGeometry() {
        deleteVbo(gridVboId)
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

        val arr = lines.toFloatArray()
        gridVertexCount = arr.size / 3
        gridVboId = uploadFloatArrayToVbo(arr, arr.size)
    }

    /**
     * Builds millimeter ruler ticks (10 mm minor, 50 mm major) around the bed edges plus
     * vector millimeter labels (50, 100, 150, 200, 250) along the front and left edges.
     */
    private fun buildRulerGeometry() {
        deleteVbo(rulerVboId)
        val w = bedWidth
        val d = bedDepth
        val z = 0.08f
        val lines = mutableListOf<Float>()

        fun seg(x1: Float, y1: Float, x2: Float, y2: Float) {
            lines += x1; lines += y1; lines += z
            lines += x2; lines += y2; lines += z
        }

        // Bed perimeter border
        seg(0f, 0f, w, 0f)
        seg(w, 0f, w, d)
        seg(w, d, 0f, d)
        seg(0f, d, 0f, 0f)

        // 7-segment vector digit helper (origin at bottom-left of glyph, size cw x ch)
        fun drawDigit(ch: Char, ox: Float, oy: Float, cw: Float, cyH: Float) {
            val midY = oy + cyH * 0.5f
            val topY = oy + cyH
            val rx = ox + cw
            val mask = when (ch) {
                '0' -> 0b1111110
                '1' -> 0b0110000
                '2' -> 0b1101101
                '3' -> 0b1111001
                '4' -> 0b0110011
                '5' -> 0b1011011
                '6' -> 0b1011111
                '7' -> 0b1110000
                '8' -> 0b1111111
                '9' -> 0b1111011
                else -> 0
            }
            if ((mask and 0b1000000) != 0) seg(ox, topY, rx, topY) // a
            if ((mask and 0b0100000) != 0) seg(rx, midY, rx, topY) // b
            if ((mask and 0b0010000) != 0) seg(rx, oy, rx, midY)   // c
            if ((mask and 0b0001000) != 0) seg(ox, oy, rx, oy)     // d
            if ((mask and 0b0000100) != 0) seg(ox, oy, ox, midY)   // e
            if ((mask and 0b0000010) != 0) seg(ox, midY, ox, topY) // f
            if ((mask and 0b0000001) != 0) seg(ox, midY, rx, midY) // g
        }

        fun drawNumberCentered(num: Int, cx: Float, oy: Float, cw: Float = 2.6f, ch: Float = 4.2f, gap: Float = 1.1f) {
            val s = num.toString()
            val totalW = s.length * cw + (s.length - 1) * gap
            var x = cx - totalW * 0.5f
            for (c in s) {
                drawDigit(c, x, oy, cw, ch)
                x += cw + gap
            }
        }

        fun drawNumberRightAligned(num: Int, rightX: Float, cy: Float, cw: Float = 2.6f, ch: Float = 4.2f, gap: Float = 1.1f) {
            val s = num.toString()
            val totalW = s.length * cw + (s.length - 1) * gap
            var x = rightX - totalW
            val oy = cy - ch * 0.5f
            for (c in s) {
                drawDigit(c, x, oy, cw, ch)
                x += cw + gap
            }
        }

        // X-axis ticks (front Y=0 and back Y=d)
        var x = 0
        while (x <= w.toInt()) {
            val isMajor = (x % 50) == 0
            val tickLen = if (isMajor) 5.0f else 2.5f
            val xf = x.toFloat()
            seg(xf, 0f, xf, -tickLen)
            seg(xf, d, xf, d + tickLen)
            if (isMajor && x > 0 && x <= w.toInt() - 6) {
                drawNumberCentered(x, xf, -10.8f)
            }
            x += 10
        }
        seg(w, 0f, w, -5.0f)
        seg(w, d, w, d + 5.0f)

        // Y-axis ticks (left X=0 and right X=w)
        var y = 0
        while (y <= d.toInt()) {
            val isMajor = (y % 50) == 0
            val tickLen = if (isMajor) 5.0f else 2.5f
            val yf = y.toFloat()
            seg(0f, yf, -tickLen, yf)
            seg(w, yf, w + tickLen, yf)
            if (isMajor && y > 0 && y <= d.toInt() - 6) {
                drawNumberRightAligned(y, -6.8f, yf)
            }
            y += 10
        }
        seg(0f, d, -5.0f, d)
        seg(w, d, w + 5.0f, d)

        val arr = lines.toFloatArray()
        rulerVertexCount = arr.size / 3
        rulerVboId = uploadFloatArrayToVbo(arr, arr.size)
    }

    private fun computeOrbitTarget(halfBedX: Float, halfBedY: Float): FloatArray {
        val raw = combinedRawBounds
        if (mode == ViewportMode.SLICED_LAYERS && gpuLayers.isNotEmpty()) {
            val topVisible = maxVisibleLayer.coerceIn(0, gpuLayers.last().layerIndex)
            val topZ = gpuLayers[topVisible].zHeight.coerceAtLeast(1f)
            val oz = (topZ * 0.5f).coerceIn(1f, 128f)
            return if (raw != null) {
                floatArrayOf(halfBedX + transform.offsetX, halfBedY + transform.offsetY, oz)
            } else {
                val gc = gcodeCenter
                if (gc != null) floatArrayOf(gc[0], gc[1], oz) else floatArrayOf(halfBedX, halfBedY, oz)
            }
        }
        if (raw != null) {
            val rotBounds = StlUtils.computeRotatedBounds(raw, transform)
            return floatArrayOf(
                halfBedX + transform.offsetX,
                halfBedY + transform.offsetY,
                (rotBounds.sizeZ * 0.5f).coerceIn(4f, 128f)
            )
        }
        return floatArrayOf(halfBedX, halfBedY, targetZ)
    }

    private fun computeGcodeCenter(preview: GcodePreviewData?): FloatArray? {
        if (preview == null || preview.layers.isEmpty()) return null
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (layer in preview.layers) {
            for (arr in layer.segmentsByTool.values) {
                var i = 0
                while (i + 5 < arr.size) {
                    val x1 = arr[i]; val y1 = arr[i + 1]
                    val x2 = arr[i + 3]; val y2 = arr[i + 4]
                    if (x1 < minX) minX = x1; if (x1 > maxX) maxX = x1
                    if (x2 < minX) minX = x2; if (x2 > maxX) maxX = x2
                    if (y1 < minY) minY = y1; if (y1 > maxY) maxY = y1
                    if (y2 < minY) minY = y2; if (y2 > maxY) maxY = y2
                    i += 6
                }
            }
        }
        return if (minX.isFinite() && maxX.isFinite() && minY.isFinite() && maxY.isFinite()) {
            floatArrayOf((minX + maxX) * 0.5f, (minY + maxY) * 0.5f)
        } else {
            null
        }
    }

    /**
     * Builds color-coded XYZ axis arrows + 3D vector labels at the bottom-left bed origin `(0, 0, 0.2)`,
     * opposite the purge tower corner `(205, 205)`.
     */
    private fun buildAxisArrowsGeometry() {
        deleteVbo(axisXVboId)
        deleteVbo(axisYVboId)
        deleteVbo(axisZVboId)

        val z0 = 0.25f
        val len = 26f
        val head = 4.2f
        val spread = 2.0f

        fun seg(list: MutableList<Float>, x1: Float, y1: Float, z1: Float, x2: Float, y2: Float, z2: Float) {
            list += x1; list += y1; list += z1
            list += x2; list += y2; list += z2
        }

        // X Axis (+X, Red) + "X" glyph
        val xLines = mutableListOf<Float>()
        seg(xLines, 0f, 0f, z0, len, 0f, z0)
        seg(xLines, len, 0f, z0, len - head, spread, z0)
        seg(xLines, len, 0f, z0, len - head, -spread, z0)
        seg(xLines, len + 2.5f, -2f, z0, len + 6.5f, 2f, z0)
        seg(xLines, len + 2.5f, 2f, z0, len + 6.5f, -2f, z0)
        val xArr = xLines.toFloatArray()
        axisXVertexCount = xArr.size / 3
        axisXVboId = uploadFloatArrayToVbo(xArr, xArr.size)

        // Y Axis (+Y, Green) + "Y" glyph
        val yLines = mutableListOf<Float>()
        seg(yLines, 0f, 0f, z0, 0f, len, z0)
        seg(yLines, 0f, len, z0, spread, len - head, z0)
        seg(yLines, 0f, len, z0, -spread, len - head, z0)
        seg(yLines, -2f, len + 6.5f, z0, 0f, len + 4.3f, z0)
        seg(yLines, 2f, len + 6.5f, z0, 0f, len + 4.3f, z0)
        seg(yLines, 0f, len + 4.3f, z0, 0f, len + 2.2f, z0)
        val yArr = yLines.toFloatArray()
        axisYVertexCount = yArr.size / 3
        axisYVboId = uploadFloatArrayToVbo(yArr, yArr.size)

        // Z Axis (+Z, Blue) + "Z" glyph
        val zLines = mutableListOf<Float>()
        seg(zLines, 0f, 0f, z0, 0f, 0f, z0 + len)
        seg(zLines, 0f, 0f, z0 + len, spread, 0f, z0 + len - head)
        seg(zLines, 0f, 0f, z0 + len, -spread, 0f, z0 + len - head)
        seg(zLines, 0f, 0f, z0 + len, 0f, spread, z0 + len - head)
        seg(zLines, 0f, 0f, z0 + len, 0f, -spread, z0 + len - head)
        val zTop = z0 + len + 6.5f
        val zBot = z0 + len + 2.5f
        seg(zLines, -2f, 0f, zTop, 2f, 0f, zTop)
        seg(zLines, 2f, 0f, zTop, -2f, 0f, zBot)
        seg(zLines, -2f, 0f, zBot, 2f, 0f, zBot)
        val zArr = zLines.toFloatArray()
        axisZVertexCount = zArr.size / 3
        axisZVboId = uploadFloatArrayToVbo(zArr, zArr.size)
    }

    private fun buildCenteredGpuMeshes(parts: List<MeshPart>): List<GpuMesh> {
        val raw = combinedRawBounds ?: return emptyList()
        val offsetX = -(raw.minX + raw.maxX) / 2f
        val offsetY = -(raw.minY + raw.maxY) / 2f
        val offsetZ = -(raw.minZ + raw.maxZ) / 2f
        val perPartBudget = (900_000 / maxOf(1, parts.size)).coerceIn(80_000, 900_000)

        return parts.mapNotNull { part ->
            loadStlToGpuVboSafely(part.id, part.stlFile, part.toolhead, offsetX, offsetY, offsetZ, perPartBudget)
        }
    }

    private fun loadStlToGpuVboSafely(
        partId: String,
        file: File,
        toolhead: Int,
        ox: Float,
        oy: Float,
        oz: Float,
        maxTriangles: Int
    ): GpuMesh? {
        return try {
            loadStlToGpuVbo(partId, file, toolhead, ox, oy, oz, maxTriangles)
        } catch (oom: OutOfMemoryError) {
            Log.w("Forge3D", "OOM staging ${file.name} at $maxTriangles tris, retrying at lower detail", oom)
            stagingByteBuf = null
            stagingFloatBuf = null
            System.gc()
            try {
                loadStlToGpuVbo(partId, file, toolhead, ox, oy, oz, maxOf(15_000, maxTriangles / 4))
            } catch (t: Throwable) {
                Log.w("Forge3D", "Fallback GPU load failed for ${file.name}", t)
                null
            }
        } catch (t: Throwable) {
            Log.w("Forge3D", "Failed to load ${file.name} to GPU VBO", t)
            null
        }
    }

    private fun loadStlToGpuVbo(
        partId: String,
        file: File,
        toolhead: Int,
        ox: Float,
        oy: Float,
        oz: Float,
        maxTriangles: Int = 900_000
    ): GpuMesh? {
        val summary = StlUtils.inspect(file)
        if (summary.triangleCount <= 0) return null

        val useClustering = summary.triangleCount > maxTriangles
        val kept = minOf(summary.triangleCount, maxTriangles).coerceAtLeast(1)
        val maxSpan = maxOf(summary.bounds.sizeX, summary.bounds.sizeY, summary.bounds.sizeZ, 1f)
        val gridRes = sqrt(maxTriangles.toFloat() * 0.5f).coerceIn(48f, 320f)
        val cellSize = if (useClustering) (maxSpan / gridRes).coerceAtLeast(0.05f) else 0f

        // Interleaved [x, y, z, nx, ny, nz] * 3 verts per triangle = 18 floats per kept triangle
        val staging = ensureStagingBuffer(kept * 18)
        staging.clear()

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
            if (emittedTris >= kept) return

            val x1: Float; val y1: Float; val z1: Float
            val x2: Float; val y2: Float; val z2: Float
            val x3: Float; val y3: Float; val z3: Float

            if (useClustering) {
                val ix1 = ((ax + ox) / cellSize).roundToInt()
                val iy1 = ((ay + oy) / cellSize).roundToInt()
                val iz1 = ((az + oz) / cellSize).roundToInt()
                val ix2 = ((bx + ox) / cellSize).roundToInt()
                val iy2 = ((by + oy) / cellSize).roundToInt()
                val iz2 = ((bz + oz) / cellSize).roundToInt()
                val ix3 = ((cx + ox) / cellSize).roundToInt()
                val iy3 = ((cy + oy) / cellSize).roundToInt()
                val iz3 = ((cz + oz) / cellSize).roundToInt()
                if ((ix1 == ix2 && iy1 == iy2 && iz1 == iz2) ||
                    (ix2 == ix3 && iy2 == iy3 && iz2 == iz3) ||
                    (ix1 == ix3 && iy1 == iy3 && iz1 == iz3)
                ) {
                    return
                }
                x1 = ix1 * cellSize; y1 = iy1 * cellSize; z1 = iz1 * cellSize
                x2 = ix2 * cellSize; y2 = iy2 * cellSize; z2 = iz2 * cellSize
                x3 = ix3 * cellSize; y3 = iy3 * cellSize; z3 = iz3 * cellSize
            } else {
                x1 = ax + ox; y1 = ay + oy; z1 = az + oz
                x2 = bx + ox; y2 = by + oy; z2 = bz + oz
                x3 = cx + ox; y3 = cy + oy; z3 = cz + oz
            }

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

            staging.put(x1); staging.put(y1); staging.put(z1); staging.put(fnx); staging.put(fny); staging.put(fnz)
            staging.put(x2); staging.put(y2); staging.put(z2); staging.put(fnx); staging.put(fny); staging.put(fnz)
            staging.put(x3); staging.put(y3); staging.put(z3); staging.put(fnx); staging.put(fny); staging.put(fnz)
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
        val vertCount = emittedTris * 3
        val vbo = uploadStagingToVbo(vertCount * 6)
        return if (vbo != 0) GpuMesh(vboId = vbo, vertexCount = vertCount, toolhead = toolhead, partId = partId) else null
    }

    private fun ensureStagingBuffer(floatCount: Int): FloatBuffer {
        val neededBytes = floatCount * 4
        val cur = stagingByteBuf
        if (cur == null || cur.capacity() < neededBytes) {
            val allocBytes = maxOf(neededBytes, 256 * 1024)
            val newByteBuf = ByteBuffer.allocateDirect(allocBytes).order(ByteOrder.nativeOrder())
            stagingByteBuf = newByteBuf
            stagingFloatBuf = newByteBuf.asFloatBuffer()
        }
        return stagingFloatBuf!!.also { it.clear() }
    }

    private fun trimStagingBuffer() {
        val cur = stagingByteBuf ?: return
        if (cur.capacity() > 4 * 1024 * 1024) {
            stagingByteBuf = null
            stagingFloatBuf = null
        }
    }

    private fun uploadFloatArrayToVbo(arr: FloatArray, floatCount: Int = arr.size): Int {
        if (floatCount <= 0) return 0
        val fb = ensureStagingBuffer(floatCount)
        fb.put(arr, 0, floatCount)
        return uploadStagingToVbo(floatCount)
    }

    private fun uploadStagingToVbo(floatCount: Int): Int {
        if (floatCount <= 0) return 0
        val fb = stagingFloatBuf ?: return 0
        fb.limit(floatCount)
        fb.position(0)
        GLES30.glGenBuffers(1, vboScratch, 0)
        val vboId = vboScratch[0]
        if (vboId == 0) return 0
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, floatCount * 4, fb, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        return vboId
    }

    private fun deleteVbo(vboId: Int) {
        if (vboId != 0) {
            vboScratch[0] = vboId
            GLES30.glDeleteBuffers(1, vboScratch, 0)
        }
    }

    private fun deleteGpuMeshes() {
        for (mesh in loadedMeshes) deleteVbo(mesh.vboId)
        loadedMeshes = emptyList()
    }

    private fun deleteGpuLayers() {
        for (layer in gpuLayers) {
            for (bead in layer.byTool.values) deleteVbo(bead.vboId)
            deleteVbo(layer.travelVboId)
        }
        gpuLayers = emptyList()
    }

    private fun deleteActiveLayerCache() {
        val c = activeLayerCache ?: return
        for (bead in c.byTool.values) deleteVbo(bead.vboId)
        deleteVbo(c.travelVboId)
        activeLayerCache = null
    }

    private fun compileProgram(vsSrc: String, fsSrc: String): Int {
        val status = IntArray(1)
        val vs = GLES30.glCreateShader(GLES30.GL_VERTEX_SHADER).also {
            GLES30.glShaderSource(it, vsSrc)
            GLES30.glCompileShader(it)
            GLES30.glGetShaderiv(it, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e("Forge3D", "VS compile error: ${GLES30.glGetShaderInfoLog(it)}")
            }
        }
        val fs = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER).also {
            GLES30.glShaderSource(it, fsSrc)
            GLES30.glCompileShader(it)
            GLES30.glGetShaderiv(it, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e("Forge3D", "FS compile error: ${GLES30.glGetShaderInfoLog(it)}")
            }
        }
        val prog = GLES30.glCreateProgram().also {
            GLES30.glAttachShader(it, vs)
            GLES30.glAttachShader(it, fs)
            GLES30.glLinkProgram(it)
            GLES30.glGetProgramiv(it, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e("Forge3D", "Program link error: ${GLES30.glGetProgramInfoLog(it)}")
            }
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    companion object {
        private const val UNIT_BEAD_VERTEX_COUNT = 18

        private fun defaultToolColors() = listOf(
            floatArrayOf(0.95f, 0.95f, 0.95f, 1f),
            floatArrayOf(0.22f, 0.74f, 0.97f, 1f),
            floatArrayOf(1.00f, 0.42f, 0.21f, 1f),
            floatArrayOf(0.32f, 0.34f, 0.38f, 1f)
        )

        private const val FLAT_VS = """#version 300 es
            layout(location = 0) in vec3 aPos;
            uniform mat4 uMvp;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val FLAT_FS = """#version 300 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() {
                fragColor = uColor;
            }
        """

        private const val LIT_VS = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            uniform mat4 uMvp;
            uniform mat4 uRot;
            out vec3 vNormal;
            void main() {
                vNormal = normalize((uRot * vec4(aNormal, 0.0)).xyz);
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val INSTANCED_BEAD_VS = """#version 300 es
            layout(location = 0) in vec3 aLocalPos;
            layout(location = 1) in vec3 aLocalNorm;
            layout(location = 2) in vec3 aStart;
            layout(location = 3) in vec3 aEnd;
            uniform mat4 uMvp;
            uniform float uLayerHeight;
            out vec3 vNormal;
            void main() {
                vec2 seg = aEnd.xy - aStart.xy;
                float len = length(seg);
                if (len < 0.0001) {
                    gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                    vNormal = vec3(0.0, 0.0, 1.0);
                    return;
                }
                vec2 fwd = seg / len;
                vec2 right = vec2(fwd.y, -fwd.x);
                vec2 pxy = mix(aStart.xy, aEnd.xy, aLocalPos.y) + right * aLocalPos.x;
                float pz = max(mix(aStart.z, aEnd.z, aLocalPos.y) + aLocalPos.z * uLayerHeight, 0.0);
                gl_Position = uMvp * vec4(pxy, pz, 1.0);
                vec2 wnxy = right * aLocalNorm.x + fwd * aLocalNorm.y;
                vNormal = normalize(vec3(wnxy, aLocalNorm.z));
            }
        """

        private const val LIT_FS = """#version 300 es
            precision highp float;
            uniform vec4 uColor;
            in vec3 vNormal;
            out vec4 fragColor;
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
                fragColor = vec4(uColor.rgb * shade, uColor.a);
            }
        """
    }
}
