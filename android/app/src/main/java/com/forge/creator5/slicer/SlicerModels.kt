package com.forge.creator5.slicer

import kotlinx.serialization.Serializable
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
    val isPaintedInlay: Boolean = false, // Closed inward-thickened inlay carved from painted surface triangles
    val sourcePaintExtruder: Int? = null, // Original 1-based paint_color extruder bucket (1..15) if painted inlay
    val isNegativePart: Boolean = false // Negative/boolean cutout volume (listed for deletion, not rendered)
)

enum class MaterialPreset(
    val displayName: String,
    val nozzleTemp: Int,
    val bedTemp: Int,
    val standbyTemp: Int,
    val fanSpeed: Int,
    val densityGPerCm3: Double,
    val chamberTemp: Int = 0,
    val useFilterFan: Boolean = false,
    val firstLayerNozzleTemp: Int = nozzleTemp,
    val maxVolumetricSpeed: Double = 18.0
) {
    PLA(
        "PLA",
        nozzleTemp = 210,
        firstLayerNozzleTemp = 220,
        bedTemp = 65,
        standbyTemp = 130,
        fanSpeed = 70,
        densityGPerCm3 = 1.24,
        maxVolumetricSpeed = 18.0
    ),
    PETG(
        "PETG",
        nozzleTemp = 240,
        firstLayerNozzleTemp = 245,
        bedTemp = 75,
        standbyTemp = 150,
        fanSpeed = 50,
        densityGPerCm3 = 1.27,
        maxVolumetricSpeed = 12.0
    ),
    TPU(
        "TPU",
        nozzleTemp = 225,
        firstLayerNozzleTemp = 225,
        bedTemp = 50,
        standbyTemp = 140,
        fanSpeed = 60,
        densityGPerCm3 = 1.21,
        maxVolumetricSpeed = 6.0
    ),
    ABS(
        "ABS",
        nozzleTemp = 255,
        firstLayerNozzleTemp = 260,
        bedTemp = 100,
        standbyTemp = 160,
        fanSpeed = 20,
        densityGPerCm3 = 1.04,
        chamberTemp = 55,
        useFilterFan = true,
        maxVolumetricSpeed = 16.0
    ),
    ASA(
        "ASA",
        nozzleTemp = 260,
        firstLayerNozzleTemp = 265,
        bedTemp = 100,
        standbyTemp = 160,
        fanSpeed = 25,
        densityGPerCm3 = 1.07,
        chamberTemp = 55,
        useFilterFan = true,
        maxVolumetricSpeed = 16.0
    ),
    PA_CF(
        "PA-CF",
        nozzleTemp = 285,
        firstLayerNozzleTemp = 290,
        bedTemp = 100,
        standbyTemp = 170,
        fanSpeed = 20,
        densityGPerCm3 = 1.18,
        chamberTemp = 60,
        useFilterFan = true,
        maxVolumetricSpeed = 12.0
    );

    companion object {
        fun fromName(name: String?): MaterialPreset {
            val upper = name?.uppercase().orEmpty()
            return when {
                upper.contains("PA-CF") || upper.contains("PA_CF") || upper.contains("PA12") || upper.contains("NYLON") -> PA_CF
                upper.contains("ASA") -> ASA
                upper.contains("ABS") -> ABS
                upper.contains("PETG") -> PETG
                upper.contains("TPU") -> TPU
                else -> PLA
            }
        }
    }
}

@Serializable
enum class SupportMode(val displayName: String) {
    NONE("Off"),
    BUILDPLATE("On Buildplate"),
    EVERYWHERE("Everywhere")
}

@Serializable
enum class SupportStructure(val displayName: String) {
    NORMAL("Normal"),
    TREE("Organic")
}

@Serializable
enum class AdhesionMode(val displayName: String) {
    NONE("None"),
    SKIRT("Skirt"),
    BRIM("Brim")
}

data class SliceConfig(
    val parts: List<MeshPart>,
    val machineProfile: MachineProfile = BuiltInProfiles.CREATOR_5,
    val printProfile: PrintProfile = BuiltInProfiles.STANDARD,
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
    val supportToolhead: Int? = null, // null = same as main model; 0..(N-1) = dedicated support toolhead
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

