package com.forge.creator5.slicer

import java.io.File

data class BoundingBox(
    val minX: Float,
    val minY: Float,
    val minZ: Float,
    val maxX: Float,
    val maxY: Float,
    val maxZ: Float
) {
    val sizeX: Float get() = maxX - minX
    val sizeY: Float get() = maxY - minY
    val sizeZ: Float get() = maxZ - minZ
}

data class PartTransform(
    val rotX: Float = 0f,
    val rotY: Float = 0f,
    val rotZ: Float = 0f,
    val scalePercent: Float = 100f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f
) {
    val scaleFactor: Float get() = (scalePercent / 100f).coerceIn(0.1f, 5f)
    val isIdentity: Boolean
        get() = rotX == 0f && rotY == 0f && rotZ == 0f &&
            scalePercent == 100f && offsetX == 0f && offsetY == 0f
}

data class MeshPart(
    val id: String,
    val name: String,
    val stlFile: File,
    val triangleCount: Int,
    val bounds: BoundingBox,
    val toolhead: Int = 0, // 0..3 maps to Creator 5 T0..T3 (Slot 1..4)
    val sourceColorHex: String? = null, // Original .3mf filament/material hex color if present
    val isPaintedInlay: Boolean = false // Closed inward-thickened inlay carved from painted surface triangles
)

enum class MaterialPreset(
    val displayName: String,
    val nozzleTemp: Int,
    val bedTemp: Int,
    val standbyTemp: Int,
    val fanSpeed: Int,
    val densityGPerCm3: Double
) {
    PLA("PLA", nozzleTemp = 220, bedTemp = 60, standbyTemp = 175, fanSpeed = 100, densityGPerCm3 = 1.24),
    PETG("PETG", nozzleTemp = 240, bedTemp = 75, standbyTemp = 180, fanSpeed = 50, densityGPerCm3 = 1.27),
    TPU("TPU", nozzleTemp = 225, bedTemp = 50, standbyTemp = 170, fanSpeed = 60, densityGPerCm3 = 1.21),
    ABS("ABS", nozzleTemp = 255, bedTemp = 100, standbyTemp = 185, fanSpeed = 20, densityGPerCm3 = 1.04);

    companion object {
        fun fromName(name: String?): MaterialPreset {
            val upper = name?.uppercase().orEmpty()
            return entries.firstOrNull { upper.contains(it.name) } ?: PLA
        }
    }
}

enum class QualityPreset(
    val displayName: String,
    val layerHeight: Double,
    val wallLineCount: Int,
    val printSpeed: Int,
    val outerWallSpeed: Int,
    val innerWallSpeed: Int,
    val infillSpeed: Int,
    val topBottomSpeed: Int,
    val firstLayerSpeed: Int,
    val travelSpeed: Int
) {
    DRAFT(
        "Draft (0.28mm)",
        layerHeight = 0.28,
        wallLineCount = 2,
        printSpeed = 180,
        outerWallSpeed = 100,
        innerWallSpeed = 150,
        infillSpeed = 180,
        topBottomSpeed = 100,
        firstLayerSpeed = 40,
        travelSpeed = 280
    ),
    STANDARD(
        "Standard (0.20mm)",
        layerHeight = 0.20,
        wallLineCount = 3,
        printSpeed = 150,
        outerWallSpeed = 80,
        innerWallSpeed = 120,
        infillSpeed = 150,
        topBottomSpeed = 80,
        firstLayerSpeed = 35,
        travelSpeed = 250
    ),
    FINE(
        "Fine (0.12mm)",
        layerHeight = 0.12,
        wallLineCount = 3,
        printSpeed = 110,
        outerWallSpeed = 60,
        innerWallSpeed = 90,
        infillSpeed = 110,
        topBottomSpeed = 60,
        firstLayerSpeed = 30,
        travelSpeed = 220
    )
}

enum class SupportMode(val displayName: String, val curaValue: String) {
    NONE("Off", "none"),
    BUILDPLATE("On Buildplate", "buildplate"),
    EVERYWHERE("Everywhere", "everywhere")
}

enum class SupportStructure(val displayName: String, val curaValue: String) {
    NORMAL("Normal", "normal"),
    TREE("Tree", "tree")
}

enum class AdhesionMode(val displayName: String, val curaValue: String) {
    NONE("None", "none"),
    SKIRT("Skirt", "skirt"),
    BRIM("Brim", "brim")
}

data class SliceConfig(
    val parts: List<MeshPart>,
    val toolheadMaterials: Map<Int, MaterialPreset> = mapOf(
        0 to MaterialPreset.PLA,
        1 to MaterialPreset.PLA,
        2 to MaterialPreset.PLA,
        3 to MaterialPreset.PLA
    ),
    val toolheadColors: Map<Int, String> = mapOf(
        0 to "#FFFFFF",
        1 to "#38BDF8",
        2 to "#FF6B35",
        3 to "#1B1B1B"
    ),
    val quality: QualityPreset = QualityPreset.STANDARD,
    val infillPercent: Int = 15,
    val supportMode: SupportMode = SupportMode.NONE,
    val supportStructure: SupportStructure = SupportStructure.NORMAL,
    val supportToolhead: Int? = null, // null = same as main model; 0..3 = dedicated support toolhead
    val adhesion: AdhesionMode = AdhesionMode.SKIRT,
    val primeTowerEnabled: Boolean = true,
    val centerOnBed: Boolean = true
)

data class SliceProgress(
    val stage: String,
    val fraction: Float
)

data class SliceResult(
    val gcodeFile: File,
    val estimatedTimeSeconds: Int,
    val filamentUsedMeters: Double,
    val layerCount: Int,
    val filamentUsedMetersByTool: List<Double> = emptyList()
)

