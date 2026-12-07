package com.forge.creator5.slicer

import com.forge.creator5.lan.FilamentSlotInfo
import kotlinx.serialization.Serializable
import java.io.File
import java.util.Locale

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

@Serializable
data class VirtualColorMix(
    val primaryToolhead: Int,
    val secondaryToolhead: Int,
    val primaryRatio: Float = 0.5f
) {
    /**
     * Deterministic Bresenham-style layer alternation so layer 0 always starts on [primaryToolhead]
     * and the ratio of [primaryToolhead] layers matches [primaryRatio].
     */
    fun pickToolheadForLayer(layerIndex: Int): Int {
        if (primaryToolhead == secondaryToolhead) return primaryToolhead
        val r = primaryRatio.coerceIn(0.05f, 0.95f)
        val idx = layerIndex.coerceAtLeast(0)
        val cur = kotlin.math.ceil(((idx + 1) * r).toDouble()).toInt()
        val prev = kotlin.math.ceil((idx * r).toDouble()).toInt()
        return if (cur > prev) primaryToolhead else secondaryToolhead
    }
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
    val isNegativePart: Boolean = false, // Negative/boolean cutout volume (listed for deletion, not rendered)
    val groupId: String = id, // Parts sharing a groupId (e.g. articulated flexy animal) move & arrange as one unit
    val virtualMix: VirtualColorMix? = null // Optional alternating-layer virtual color blend (e.g. Black + White -> Gray)
) {
    fun effectiveToolheads(maxToolIdx: Int = 3): List<Int> {
        if (isNegativePart) return emptyList()
        val p = toolhead.coerceIn(0, maxToolIdx)
        val mix = virtualMix ?: return listOf(p)
        val a = mix.primaryToolhead.coerceIn(0, maxToolIdx)
        val b = mix.secondaryToolhead.coerceIn(0, maxToolIdx)
        return if (a == b) listOf(a) else listOf(a, b)
    }
}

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
    val filamentUsedMetersByTool: List<Double> = emptyList(),
    val gcodeAnalysis: SlicedGcodeAnalysis? = null
)

/**
 * Matches imported model colors (`MeshPart.sourceColorHex`) to the closest loaded
 * filament spools (`FilamentSlotInfo.materialColor`) on the connected printer.
 */
object FilamentColorMatcher {

    fun remapPartsToPrinterSlots(
        parts: List<MeshPart>,
        slots: List<FilamentSlotInfo>,
        maxToolheads: Int = 4
    ): List<MeshPart> {
        if (parts.isEmpty() || maxToolheads <= 0) return parts
        val loaded = slots
            .filter { it.hasFilament && (it.slotId - 1) in 0 until maxToolheads }
            .sortedBy { it.slotId }
        if (loaded.isEmpty()) return parts

        val loadedTools = loaded.map { it.slotId - 1 }
        val loadedRgbs = loaded.associate { (it.slotId - 1) to parseRgb(it.materialColor) }

        data class GroupKey(val origTool: Int, val hex: String?)

        val groups = linkedSetOf<GroupKey>()
        for (part in parts) {
            if (!part.isNegativePart) {
                groups += GroupKey(part.toolhead.coerceIn(0, maxToolheads - 1), normalizeHex(part.sourceColorHex))
            }
        }
        if (groups.isEmpty()) return parts

        val groupList = groups.toList()
        val assigned = HashMap<GroupKey, Int>(groupList.size)
        val usedSlots = HashSet<Int>(loadedTools.size)

        // 1. Greedy 1-to-1 perceptual RGB matching for groups that carry a model hex color
        data class Candidate(val group: GroupKey, val slotTool: Int, val distSq: Double)
        val candidates = ArrayList<Candidate>()
        for (g in groupList) {
            val rgb = parseRgb(g.hex) ?: continue
            for (slotTool in loadedTools) {
                val slotRgb = loadedRgbs[slotTool] ?: continue
                candidates += Candidate(g, slotTool, colorDistanceSq(rgb, slotRgb))
            }
        }
        candidates.sortBy { it.distSq }
        for (c in candidates) {
            if (c.group !in assigned && c.slotTool !in usedSlots) {
                assigned[c.group] = c.slotTool
                usedSlots += c.slotTool
            }
        }

        // 2. Any leftover colored groups (more model colors than loaded spools) -> closest overall
        for (g in groupList) {
            if (g in assigned && assigned[g] != null) continue
            val rgb = parseRgb(g.hex) ?: continue
            val best = loadedTools.minByOrNull { slotTool ->
                val slotRgb = loadedRgbs[slotTool]
                if (slotRgb != null) colorDistanceSq(rgb, slotRgb) else Double.MAX_VALUE
            }
            if (best != null) {
                assigned[g] = best
                usedSlots += best
            }
        }

        // 3. Uncolored parts (.stl) -> keep loaded slot if valid, else pick unused/first loaded slot
        var rr = 0
        for (g in groupList) {
            if (g in assigned) continue
            val pick = when {
                g.origTool in loadedTools && g.origTool !in usedSlots -> g.origTool
                loadedTools.any { it !in usedSlots } -> loadedTools.first { it !in usedSlots }
                g.origTool in loadedTools -> g.origTool
                else -> loadedTools[rr++ % loadedTools.size]
            }
            assigned[g] = pick
            usedSlots += pick
        }

        return parts.map { part ->
            if (part.isNegativePart) {
                part
            } else {
                val key = GroupKey(part.toolhead.coerceIn(0, maxToolheads - 1), normalizeHex(part.sourceColorHex))
                val target = assigned[key] ?: part.toolhead
                if (part.toolhead == target) part else part.copy(toolhead = target)
            }
        }
    }

    private fun normalizeHex(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val clean = raw.trim().removePrefix("#")
        if (clean.length < 6) return null
        val six = clean.substring(0, 6)
        if (!six.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return "#${six.uppercase(Locale.US)}"
    }

    private fun parseRgb(raw: String?): IntArray? {
        val norm = normalizeHex(raw) ?: return null
        val rgb = norm.substring(1).toIntOrNull(16) ?: return null
        return intArrayOf((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
    }

    /** Redmean-weighted perceptual RGB distance squared. */
    private fun colorDistanceSq(a: IntArray, b: IntArray): Double {
        val rMean = (a[0] + b[0]) / 2.0
        val dr = (a[0] - b[0]).toDouble()
        val dg = (a[1] - b[1]).toDouble()
        val db = (a[2] - b[2]).toDouble()
        return (2.0 + rMean / 256.0) * dr * dr + 4.0 * dg * dg + (2.0 + (255.0 - rMean) / 256.0) * db * db
    }
}

/**
 * Arranges object groups on the build plate without breaking internal relative positions
 * (e.g., disconnected segments of a flexy animal share one groupId and move together).
 */
object PlateArranger {

    data class GroupShift(
        val groupId: String,
        val dx: Float,
        val dy: Float,
        val dz: Float
    )

    data class ArrangeResult(
        val shiftsByGroup: Map<String, GroupShift>,
        val fitsOnBed: Boolean
    )

    private data class GroupBox(
        val groupId: String,
        val bounds: BoundingBox
    )

    private data class PlacedGroup(
        val group: GroupBox,
        val targetMinX: Float,
        val targetMinY: Float
    )

    fun computeGroupArrange(
        parts: List<MeshPart>,
        bedWidthMm: Float,
        bedDepthMm: Float,
        gapMm: Float = 6f,
        marginMm: Float = 8f
    ): ArrangeResult {
        if (parts.isEmpty()) return ArrangeResult(emptyMap(), fitsOnBed = true)

        val grouped = parts.groupBy { it.groupId }.map { (gid, groupParts) ->
            val ref = groupParts.filterNot { it.isNegativePart }.ifEmpty { groupParts }
            GroupBox(
                groupId = gid,
                bounds = BoundingBox(
                    minX = ref.minOf { it.bounds.minX },
                    minY = ref.minOf { it.bounds.minY },
                    minZ = ref.minOf { it.bounds.minZ },
                    maxX = ref.maxOf { it.bounds.maxX },
                    maxY = ref.maxOf { it.bounds.maxY },
                    maxZ = ref.maxOf { it.bounds.maxZ }
                )
            )
        }

        val usableW = (bedWidthMm - 2f * marginMm).coerceAtLeast(20f)
        val usableD = (bedDepthMm - 2f * marginMm).coerceAtLeast(20f)

        if (grouped.size == 1) {
            val g = grouped.first()
            val b = g.bounds
            val shift = GroupShift(
                groupId = g.groupId,
                dx = -(b.minX + b.maxX) / 2f,
                dy = -(b.minY + b.maxY) / 2f,
                dz = -b.minZ
            )
            val fits = b.sizeX <= usableW + 0.01f && b.sizeY <= usableD + 0.01f
            return ArrangeResult(mapOf(g.groupId to shift), fitsOnBed = fits)
        }

        val sorted = grouped.sortedWith(
            compareByDescending<GroupBox> { maxOf(it.bounds.sizeX, it.bounds.sizeY) }
                .thenByDescending { it.bounds.sizeX * it.bounds.sizeY }
        )

        fun packRows(rowLimit: Float): Triple<List<PlacedGroup>, Float, Float> {
            val placed = mutableListOf<PlacedGroup>()
            var cursorX = 0f
            var cursorY = 0f
            var rowHeight = 0f
            var totalW = 0f

            for (g in sorted) {
                val w = g.bounds.sizeX.coerceAtLeast(0.1f)
                val d = g.bounds.sizeY.coerceAtLeast(0.1f)
                if (cursorX > 0f && cursorX + w > rowLimit) {
                    cursorX = 0f
                    cursorY += rowHeight + gapMm
                    rowHeight = 0f
                }
                placed += PlacedGroup(g, cursorX, cursorY)
                cursorX += w + gapMm
                if (d > rowHeight) rowHeight = d
                totalW = maxOf(totalW, cursorX - gapMm)
            }
            val totalH = cursorY + rowHeight
            return Triple(placed, totalW, totalH)
        }

        val totalArea = sorted.sumOf {
            ((it.bounds.sizeX + gapMm) * (it.bounds.sizeY + gapMm)).toDouble()
        }
        val maxGroupW = sorted.maxOf { it.bounds.sizeX }
        val balancedLimit = minOf(
            usableW,
            maxOf(maxGroupW, kotlin.math.sqrt(totalArea * 1.15).toFloat())
        )

        var (placed, totalW, totalH) = packRows(balancedLimit)
        if (totalH > usableD && balancedLimit < usableW) {
            val fallback = packRows(usableW)
            placed = fallback.first
            totalW = fallback.second
            totalH = fallback.third
        }

        val shifts = placed.associate { p ->
            val targetX = p.targetMinX - totalW / 2f
            val targetY = p.targetMinY - totalH / 2f
            p.group.groupId to GroupShift(
                groupId = p.group.groupId,
                dx = targetX - p.group.bounds.minX,
                dy = targetY - p.group.bounds.minY,
                dz = -p.group.bounds.minZ
            )
        }
        val fits = totalW <= usableW + 0.01f && totalH <= usableD + 0.01f
        return ArrangeResult(shiftsByGroup = shifts, fitsOnBed = fits)
    }
}

