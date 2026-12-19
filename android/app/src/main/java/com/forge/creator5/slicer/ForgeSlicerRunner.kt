package com.forge.creator5.slicer

import android.content.Context
import com.forge.slicer.ForgeSlicer
import com.forge.slicer.SlicerConfig as NativeSlicerConfig
import com.forge.slicer.SlicerModel
import com.forge.slicer.SliceProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import ru.ytkab0bp.slicebeam.slic3r.Native
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.sqrt

data class ToolheadProfile(
    val index: Int,
    val colorHex: String,
    val materialType: String,
    val nozzleDiameterMm: Double = 0.4,
    val nozzleTemp: Int,
    val firstLayerNozzleTemp: Int,
    val bedTemp: Int,
    val firstLayerBedTemp: Int,
    val idleTemp: Int,
    val chamberTemp: Int = 0,
    val densityGPerCm3: Double,
    val fanSpeed: Int,
    val maxVolumetricSpeed: Double = 18.0
)

data class PrusaSliceProfile(
    val machineProfile: MachineProfile,
    val printerOptions: Map<String, String>,
    val printOptions: Map<String, String>,
    val toolheads: List<ToolheadProfile>
) {
    /**
     * Converts this pure-Kotlin profile into a native [NativeSlicerConfig] for `libslic3r`.
     * Note: [NativeSlicerConfig.toMergedIniString] touches JNI (`PrintConfigDef`), so this
     * conversion is intentionally separated from [ForgeSlicerRunner.buildPrusaProfile].
     */
    fun toSlicerConfig(): NativeSlicerConfig {
        val cfg = NativeSlicerConfig.createMultiToolheadDefault(machineProfile.toolheadCount.coerceAtLeast(1))
            .setBedSize(machineProfile.bedWidthMm, machineProfile.bedDepthMm, machineProfile.bedHeightMm)

        for ((k, v) in printerOptions) {
            cfg.setPrinterOption(k, v)
        }
        for ((k, v) in printOptions) {
            cfg.setPrintOption(k, v)
        }
        for (th in toolheads) {
            cfg.getToolhead(th.index)
                .setColorHex(th.colorHex)
                .setMaterialType(th.materialType)
                .setNozzleDiameter(th.nozzleDiameterMm)
                .setFilamentDiameter(1.75)
                .setDensity(th.densityGPerCm3)
                .setNozzleTemp(th.nozzleTemp)
                .setFirstLayerNozzleTemp(th.firstLayerNozzleTemp)
                .setBedTemp(th.bedTemp)
                .setFirstLayerBedTemp(th.firstLayerBedTemp)
                .setIdleTemp(th.idleTemp)
                .setChamberTemp(th.chamberTemp)
                .setChamberMinimalTemp(th.chamberTemp)
                .setExtraOption("filament_max_volumetric_speed", th.maxVolumetricSpeed.toString())
                .setExtraOption("filament_retract_length", machineProfile.retractLengthMm.toString())
                .setExtraOption("filament_retract_speed", machineProfile.retractSpeedMmS.toString())
                .setExtraOption("filament_deretract_speed", machineProfile.retractSpeedMmS.toString())
                .setExtraOption("filament_retract_lift", machineProfile.retractLiftMm.toString())
                .setExtraOption("filament_retract_length_toolchange", machineProfile.retractLengthToolchangeMm.toString())
                .setExtraOption("filament_wipe", "1")
                .setExtraOption("filament_minimal_purge_on_wipe_tower", "0.8")
                .setExtraOption("min_fan_speed", th.fanSpeed.toString())
                .setExtraOption("max_fan_speed", th.fanSpeed.toString())
                .setExtraOption("bridge_fan_speed", "100")
                .setExtraOption("disable_fan_first_layers", "1")
                .setExtraOption("full_fan_speed_layer", "2")
                .setExtraOption("overhang_fan_speed_2", "100")
                .setExtraOption("overhang_fan_speed_3", "100")
        }
        return cfg
    }
}

/**
 * Invokes the SliceBeam / PrusaSlicer native Android engine (`libslic3r` via `com.forge.slicer`)
 * configured dynamically from [MachineProfile] and [PrintProfile].
 */
class ForgeSlicerRunner(private val context: Context) {

    companion object {
        private val HEX_COLOR_RE = Regex("^[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$")
        private val WS_RE = Regex("\\s+")
        private val TOOL_CMD_RE = Regex("^T(\\d+)$")

        private val ORCA_INCOMPATIBLE_PRUSA_KEYS = setOf(
            "fuzzy_skin",
            "ironing_type",
            "gcode_label_objects",
            "host_type",
            "default_filament_profile",
            "default_print_profile",
            "filament_settings_id",
            "print_settings_id",
            "printer_settings_id",
            "thumbnails",
            "bridge_acceleration",
            "bridge_speed",
            "default_acceleration",
            "small_perimeter_speed",
            "travel_acceleration",
            "travel_speed",
            "travel_speed_z",
            "machine_max_acceleration_e",
            "machine_max_acceleration_extruding",
            "machine_max_acceleration_retracting",
            "machine_max_acceleration_travel",
            "machine_max_acceleration_x",
            "machine_max_acceleration_y",
            "machine_max_acceleration_z",
            "machine_max_jerk_e",
            "machine_max_jerk_x",
            "machine_max_jerk_y",
            "machine_max_jerk_z",
            "machine_min_extruding_rate",
            "machine_min_travel_rate"
        )

        val DEFAULT_TOOLHEAD_COLORS = listOf("#FFFFFF", "#38BDF8", "#FF6B35", "#1B1B1B")

        @Volatile
        private var initialized = false
        private val initLock = Any()

        fun normalizeHexColor(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().removePrefix("#")
            if (!HEX_COLOR_RE.matches(clean)) return null
            return "#${clean.substring(0, 6).uppercase(Locale.US)}"
        }

        fun resolveToolheadColors(config: SliceConfig): List<String> {
            val count = config.machineProfile.toolheadCount.coerceAtLeast(1)
            return (0 until count).map { t ->
                normalizeHexColor(config.toolheadColors[t])
                    ?: normalizeHexColor(
                        config.parts.firstOrNull { it.toolhead == t && !it.sourceColorHex.isNullOrBlank() }?.sourceColorHex
                    )
                    ?: DEFAULT_TOOLHEAD_COLORS[t % DEFAULT_TOOLHEAD_COLORS.size]
            }
        }

        /**
         * Canonical starting toolhead (0-based `0..(N-1)`), matching the lowest assigned part toolhead.
         */
        fun primaryToolhead(config: SliceConfig): Int {
            val maxToolIdx = (config.machineProfile.toolheadCount - 1).coerceAtLeast(0)
            val printable = config.parts.filterNot { it.isNegativePart }.ifEmpty { config.parts }
            return printable.minOfOrNull { it.toolhead.coerceIn(0, maxToolIdx) } ?: 0
        }

        /**
         * Pure JVM-testable builder producing the exact PrusaSlicer (`libslic3r`) machine,
         * print, and per-toolhead filament options from [SliceConfig.machineProfile] and
         * [SliceConfig.printProfile].
         */
        fun buildPrusaProfile(config: SliceConfig): PrusaSliceProfile {
            require(config.parts.isNotEmpty()) { "At least one mesh part is required to slice." }

            val m = config.machineProfile
            val p = config.printProfile
            val toolCount = m.toolheadCount.coerceAtLeast(1)
            val maxToolIdx = toolCount - 1
            val printableParts = config.parts.filterNot { it.isNegativePart }.ifEmpty { config.parts }

            val activeMaterials = printableParts.map {
                config.toolheadMaterials[it.toolhead.coerceIn(0, maxToolIdx)] ?: MaterialPreset.PLA
            }
            val bedTemp = activeMaterials.maxOf { it.bedTemp }.coerceAtMost(m.maxBedTemp)
            val chamberTemp = if (m.supportsActiveChamber) {
                activeMaterials.maxOf { it.chamberTemp }.coerceAtMost(m.maxChamberTemp)
            } else {
                0
            }
            val filterFanPwm = if (m.supportsFilterFan && activeMaterials.any { it.useFilterFan }) 200 else 0

            val primaryTool = primaryToolhead(config)
            val supportTool = (config.supportToolhead ?: primaryTool).coerceIn(0, maxToolIdx)
            val usedToolheads = buildSet {
                printableParts.forEach { add(it.toolhead.coerceIn(0, maxToolIdx)) }
                if (p.supportMode != SupportMode.NONE) add(supportTool)
            }
            val enablePrimeTower = p.primeTowerEnabled && toolCount > 1 && usedToolheads.size > 1

            val infillPct = p.infillPercent.coerceIn(0, 100)
            val topLayers = ceil(1.0 / p.layerHeight - 1e-6).toInt().coerceAtLeast(3)
            val bottomLayers = ceil(0.6 / p.layerHeight - 1e-6).toInt().coerceAtLeast(3)

            val printerOptions = linkedMapOf(
                "printer_technology" to "FFF",
                "bed_shape" to m.bedShapeString,
                "max_print_height" to m.bedHeightMm.toInt().toString(),
                "binary_gcode" to "0",
                "gcode_flavor" to m.gcodeFlavor,
                "single_extruder_multi_material" to
                    if (m.multiMaterialMode == MultiMaterialMode.SINGLE_EXTRUDER_MMU) "1" else "0",
                "single_extruder_multi_material_priming" to "0",
                "use_relative_e_distances" to if (m.useRelativeE) "1" else "0",
                "z_offset" to "0",
                "min_layer_height" to "0.08",
                "max_layer_height" to "0.32",
                "retract_length" to m.retractLengthMm.toString(),
                "retract_lift" to m.retractLiftMm.toString(),
                "retract_speed" to m.retractSpeedMmS.toString(),
                "deretract_speed" to m.retractSpeedMmS.toString(),
                "retract_before_travel" to "2",
                "retract_length_toolchange" to m.retractLengthToolchangeMm.toString(),
                "retract_restart_extra_toolchange" to "0",
                "wipe" to "1",
                "machine_limits_usage" to "time_estimate_only",
                "machine_max_feedrate_x" to m.maxFeedrateX.toString(),
                "machine_max_feedrate_y" to m.maxFeedrateY.toString(),
                "machine_max_feedrate_z" to m.maxFeedrateZ.toString(),
                "machine_max_feedrate_e" to m.maxFeedrateE.toString(),
                "machine_max_acceleration_x" to m.maxAccelX.toString(),
                "machine_max_acceleration_y" to m.maxAccelY.toString(),
                "machine_max_acceleration_z" to m.maxAccelZ.toString(),
                "machine_max_acceleration_e" to m.maxAccelE.toString(),
                "machine_max_acceleration_extruding" to m.maxAccelX.toString(),
                "machine_max_acceleration_retracting" to m.maxAccelE.toString(),
                "machine_max_acceleration_travel" to "20000",
                "machine_max_jerk_x" to m.maxJerkX.toString(),
                "machine_max_jerk_y" to m.maxJerkY.toString(),
                "machine_max_jerk_z" to m.maxJerkZ.toString(),
                "machine_max_jerk_e" to m.maxJerkE.toString(),
                "before_layer_gcode" to "",
                "start_gcode" to m.buildStartGcode(chamberTemp, filterFanPwm),
                "toolchange_gcode" to m.buildToolchangeGcode(),
                "end_gcode" to m.buildEndGcode()
            )

            val printOptions = linkedMapOf(
                "layer_height" to p.layerHeight.toString(),
                "first_layer_height" to p.firstLayerHeight.toString(),
                "perimeters" to p.wallLineCount.toString(),
                "top_solid_layers" to topLayers.toString(),
                "bottom_solid_layers" to bottomLayers.toString(),
                "seam_position" to "aligned",
                "fill_density" to "$infillPct%",
                "fill_pattern" to p.infillPattern.prusaValue,
                "perimeter_speed" to p.innerWallSpeed.toString(),
                "external_perimeter_speed" to p.outerWallSpeed.toString(),
                "infill_speed" to p.infillSpeed.toString(),
                "solid_infill_speed" to p.solidInfillSpeed.toString(),
                "top_solid_infill_speed" to p.topBottomSpeed.toString(),
                "small_perimeter_speed" to (p.outerWallSpeed / 2).coerceAtLeast(40).toString(),
                "gap_fill_speed" to p.innerWallSpeed.toString(),
                "max_print_speed" to p.innerWallSpeed.coerceAtLeast(p.infillSpeed).toString(),
                "first_layer_speed" to p.firstLayerSpeed.toString(),
                "travel_speed" to p.travelSpeed.toString(),
                "bridge_speed" to "25",
                "bridge_flow_ratio" to "0.85",
                "default_acceleration" to m.defaultAccel.toString(),
                "perimeter_acceleration" to m.perimeterAccel.toString(),
                "external_perimeter_acceleration" to m.externalPerimeterAccel.toString(),
                "infill_acceleration" to m.infillAccel.toString(),
                "solid_infill_acceleration" to m.solidInfillAccel.toString(),
                "top_solid_infill_acceleration" to m.topSolidInfillAccel.toString(),
                "first_layer_acceleration" to m.firstLayerAccel.toString(),
                "travel_acceleration" to m.travelAccel.toString(),
                "extrusion_width" to "0.42",
                "external_perimeter_extrusion_width" to "0.42",
                "perimeter_extrusion_width" to "0.45",
                "infill_extrusion_width" to "0.45",
                "solid_infill_extrusion_width" to "0.42",
                "top_infill_extrusion_width" to "0.42",
                "first_layer_extrusion_width" to "0.50",
                "only_retract_when_crossing_perimeters" to "1",
                "threads" to Runtime.getRuntime().availableProcessors().coerceIn(2, 6).toString(),
                "resolution" to "0",
                "gcode_resolution" to "0.0125",
                "slice_closing_radius" to "0.049",
                "arc_fitting" to "emit_center",
                "ooze_prevention" to "0",
                "standby_temperature_delta" to "-80",
                "support_material_extruder" to (supportTool + 1).toString(),
                "support_material_interface_extruder" to (supportTool + 1).toString(),
                "wipe_tower" to if (enablePrimeTower) "1" else "0",
                "wipe_tower_x" to m.wipeTowerX.toInt().toString(),
                "wipe_tower_y" to m.wipeTowerY.toInt().toString(),
                "wipe_tower_width" to m.wipeTowerWidthMm.toInt().toString(),
                "wipe_tower_brim_width" to m.wipeTowerBrimWidthMm.toInt().toString(),
                "wipe_tower_no_sparse_layers" to "1",
                "wipe_tower_cone_angle" to "0",
                "wipe_tower_bridging" to "10",
                "wipe_tower_extra_spacing" to "160%",
                "wipe_tower_extra_flow" to "100%"
            )

            when (p.adhesion) {
                AdhesionMode.NONE -> {
                    printOptions["skirts"] = "0"
                    printOptions["brim_width"] = "0"
                }
                AdhesionMode.SKIRT -> {
                    printOptions["skirts"] = "2"
                    printOptions["brim_width"] = "0"
                }
                AdhesionMode.BRIM -> {
                    printOptions["skirts"] = "0"
                    printOptions["brim_width"] = "6"
                }
            }

            if (p.supportMode != SupportMode.NONE) {
                printOptions["support_material"] = "1"
                printOptions["support_material_auto"] = "1"
                printOptions["support_material_buildplate_only"] =
                    if (p.supportMode == SupportMode.BUILDPLATE) "1" else "0"
                printOptions["support_material_style"] =
                    if (p.supportStructure == SupportStructure.TREE) "organic" else "grid"
                printOptions["support_material_contact_distance"] = "0.2"
                printOptions["support_material_xy_spacing"] = "0.6"
                printOptions["support_material_interface_layers"] = "3"
                printOptions["support_material_interface_spacing"] = "0.2"
                printOptions["support_material_spacing"] = "2.5"
            } else {
                printOptions["support_material"] = "0"
            }

            val colors = resolveToolheadColors(config)
            val toolheads = (0 until toolCount).map { t ->
                val mat = config.toolheadMaterials[t] ?: MaterialPreset.PLA
                val clampedNozzle = mat.nozzleTemp.coerceAtMost(m.maxNozzleTemp)
                val clampedFirstNozzle = mat.firstLayerNozzleTemp.coerceAtMost(m.maxNozzleTemp)
                ToolheadProfile(
                    index = t,
                    colorHex = colors[t],
                    materialType = mat.displayName,
                    nozzleDiameterMm = m.nozzleDiameterMm,
                    nozzleTemp = clampedNozzle,
                    firstLayerNozzleTemp = clampedFirstNozzle,
                    bedTemp = bedTemp,
                    firstLayerBedTemp = bedTemp,
                    idleTemp = mat.standbyTemp.coerceAtMost(m.maxNozzleTemp),
                    chamberTemp = chamberTemp,
                    densityGPerCm3 = mat.densityGPerCm3,
                    fanSpeed = mat.fanSpeed,
                    maxVolumetricSpeed = mat.maxVolumetricSpeed
                )
            }

            return PrusaSliceProfile(
                machineProfile = m,
                printerOptions = printerOptions,
                printOptions = printOptions,
                toolheads = toolheads
            )
        }

        /**
         * Packages one or more STL [MeshPart]s into a single multi-part `.3mf` assembly so
         * `libslic3r` preserves exact relative X/Y/Z offsets across parts and binds each part
         * to its 1-based extruder (`toolhead + 1`) via `Metadata/model_settings.config`.
         *
         * Streams binary and ASCII STL triangles in O(1) memory.
         */
        fun writeAssembly3mf(parts: List<MeshPart>, dest3mf: File, maxToolheads: Int = 4) {
            require(parts.isNotEmpty()) { "At least one mesh part is required." }
            dest3mf.parentFile?.mkdirs()
            val maxToolIdx = (maxToolheads - 1).coerceAtLeast(0)

            val contentTypes = """
                <?xml version="1.0" encoding="UTF-8"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="model" ContentType="application/vnd.ms-package.3dmanufacturing-3dmodel+xml"/>
                  <Default Extension="config" ContentType="text/plain"/>
                </Types>
            """.trimIndent()

            val rels = """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Target="/3D/3dmodel.model" Id="rel-1" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/>
                </Relationships>
            """.trimIndent()

            val rootModel = buildString {
                append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                append("<model xmlns=\"http://schemas.microsoft.com/3dmanufacturing/core/2015/02\" ")
                append("xmlns:p=\"http://schemas.microsoft.com/3dmanufacturing/production/2015/06\" unit=\"millimeter\">\n")
                append("  <resources>\n")
                append("    <object id=\"1000\" type=\"model\">\n")
                append("      <components>\n")
                for (i in parts.indices) {
                    val partId = i + 1
                    append("        <component p:path=\"/3D/Objects/object_1.model\" objectid=\"$partId\" transform=\"1 0 0 0 1 0 0 0 1 0 0 0\"/>\n")
                }
                append("      </components>\n")
                append("    </object>\n")
                append("  </resources>\n")
                append("  <build>\n")
                append("    <item objectid=\"1000\" transform=\"1 0 0 0 1 0 0 0 1 0 0 0\" printable=\"1\"/>\n")
                append("  </build>\n")
                append("</model>\n")
            }

            val modelSettings = buildString {
                val printable = parts.filterNot { it.isNegativePart }.ifEmpty { parts }
                val primary = printable.minOfOrNull { it.toolhead.coerceIn(0, maxToolIdx) } ?: 0
                append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                append("<config>\n")
                append("  <object id=\"1000\">\n")
                append("    <metadata key=\"name\" value=\"ForgeAssembly\"/>\n")
                append("    <metadata key=\"extruder\" value=\"${primary + 1}\"/>\n")
                parts.forEachIndexed { i, part ->
                    val partId = i + 1
                    val safeName = escapeXmlAttr(part.name.ifBlank { "part_$partId" })
                    val extruder1Based = part.toolhead.coerceIn(0, maxToolIdx) + 1
                    val subtype = if (part.isNegativePart) "negative_part" else "normal_part"
                    append("    <part id=\"$partId\" subtype=\"$subtype\">\n")
                    append("      <metadata key=\"name\" value=\"$safeName\"/>\n")
                    append("      <metadata key=\"extruder\" value=\"$extruder1Based\"/>\n")
                    append("    </part>\n")
                }
                append("  </object>\n")
                append("</config>\n")
            }

            ZipOutputStream(BufferedOutputStream(FileOutputStream(dest3mf), 64 * 1024)).use { zos ->
                writeTextEntry(zos, "[Content_Types].xml", contentTypes)
                writeTextEntry(zos, "_rels/.rels", rels)
                writeTextEntry(zos, "3D/3dmodel.model", rootModel)
                writeTextEntry(zos, "Metadata/model_settings.config", modelSettings)

                zos.putNextEntry(ZipEntry("3D/Objects/object_1.model"))
                val writer = BufferedWriter(OutputStreamWriter(zos, Charsets.UTF_8), 64 * 1024)
                writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                writer.write("<model xmlns=\"http://schemas.microsoft.com/3dmanufacturing/core/2015/02\" unit=\"millimeter\">\n")
                writer.write("  <resources>\n")
                parts.forEachIndexed { idx, part ->
                    val partId = idx + 1
                    val welded = weldStlToIndexedMesh(part.stlFile)
                    writer.write("    <object id=\"$partId\" type=\"model\">\n")
                    writer.write("      <mesh>\n")
                    writer.write("        <vertices>\n")
                    for (v in 0 until welded.vertexCount) {
                        val base = v * 3
                        writer.write("          <vertex x=\"${welded.coords[base]}\" y=\"${welded.coords[base + 1]}\" z=\"${welded.coords[base + 2]}\"/>\n")
                    }
                    writer.write("        </vertices>\n")
                    writer.write("        <triangles>\n")
                    for (t in 0 until welded.triangleCount) {
                        val base = t * 3
                        writer.write("          <triangle v1=\"${welded.indices[base]}\" v2=\"${welded.indices[base + 1]}\" v3=\"${welded.indices[base + 2]}\"/>\n")
                    }
                    writer.write("        </triangles>\n")
                    writer.write("      </mesh>\n")
                    writer.write("    </object>\n")
                }
                writer.write("  </resources>\n")
                writer.write("</model>\n")
                writer.flush()
                zos.closeEntry()
            }
        }

        private class WeldedMesh(
            val coords: FloatArray,
            val vertexCount: Int,
            val indices: IntArray,
            val triangleCount: Int
        )

        private class VertexWelder(initialVerts: Int = 4096) {
            var coords = FloatArray(initialVerts * 3)
                private set
            var vertexCount = 0
                private set
            var indices = IntArray(initialVerts * 6)
                private set
            private var indexCount = 0
            private var table = IntArray(8192) { -1 }

            private fun normZero(v: Float): Float = if (v == 0f) 0f else v

            private fun rehash() {
                val newTable = IntArray(table.size * 2) { -1 }
                val mask = newTable.size - 1
                for (i in 0 until vertexCount) {
                    val base = i * 3
                    val bx = java.lang.Float.floatToRawIntBits(coords[base])
                    val by = java.lang.Float.floatToRawIntBits(coords[base + 1])
                    val bz = java.lang.Float.floatToRawIntBits(coords[base + 2])
                    var h = (bx * 73856093) xor (by * 19349663) xor (bz * 83492791)
                    h = h xor (h ushr 16)
                    var slot = h and mask
                    while (newTable[slot] != -1) {
                        slot = (slot + 1) and mask
                    }
                    newTable[slot] = i
                }
                table = newTable
            }

            private fun getOrInsert(rawX: Float, rawY: Float, rawZ: Float): Int {
                val x = normZero(rawX)
                val y = normZero(rawY)
                val z = normZero(rawZ)
                val bx = java.lang.Float.floatToRawIntBits(x)
                val by = java.lang.Float.floatToRawIntBits(y)
                val bz = java.lang.Float.floatToRawIntBits(z)
                var h = (bx * 73856093) xor (by * 19349663) xor (bz * 83492791)
                h = h xor (h ushr 16)
                val mask = table.size - 1
                var slot = h and mask
                while (table[slot] != -1) {
                    val existing = table[slot]
                    val base = existing * 3
                    if (java.lang.Float.floatToRawIntBits(coords[base]) == bx &&
                        java.lang.Float.floatToRawIntBits(coords[base + 1]) == by &&
                        java.lang.Float.floatToRawIntBits(coords[base + 2]) == bz
                    ) {
                        return existing
                    }
                    slot = (slot + 1) and mask
                }

                if ((vertexCount + 1) * 10 >= table.size * 7) {
                    rehash()
                    val newMask = table.size - 1
                    slot = h and newMask
                    while (table[slot] != -1) {
                        slot = (slot + 1) and newMask
                    }
                }

                val newIdx = vertexCount
                if ((newIdx + 1) * 3 > coords.size) {
                    coords = coords.copyOf(coords.size * 2)
                }
                val base = newIdx * 3
                coords[base] = x
                coords[base + 1] = y
                coords[base + 2] = z
                vertexCount++
                table[slot] = newIdx
                return newIdx
            }

            fun addTriangle(
                x1: Float, y1: Float, z1: Float,
                x2: Float, y2: Float, z2: Float,
                x3: Float, y3: Float, z3: Float
            ) {
                val i1 = getOrInsert(x1, y1, z1)
                val i2 = getOrInsert(x2, y2, z2)
                val i3 = getOrInsert(x3, y3, z3)
                if (i1 == i2 || i2 == i3 || i3 == i1) return
                if (indexCount + 3 > indices.size) {
                    indices = indices.copyOf(indices.size * 2)
                }
                indices[indexCount++] = i1
                indices[indexCount++] = i2
                indices[indexCount++] = i3
            }

            fun build(): WeldedMesh = WeldedMesh(
                coords = coords,
                vertexCount = vertexCount,
                indices = indices,
                triangleCount = indexCount / 3
            )
        }

        private fun writeTextEntry(zos: ZipOutputStream, name: String, text: String) {
            zos.putNextEntry(ZipEntry(name))
            zos.write(text.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        private fun weldStlToIndexedMesh(stlFile: File): WeldedMesh {
            val summary = StlUtils.inspect(stlFile)
            val welder = VertexWelder(maxOf(256, summary.triangleCount / 2))
            if (summary.isBinary) {
                val h = ByteArray(84)
                FileInputStream(stlFile).use { it.read(h) }
                val rawCount = ByteBuffer.wrap(h, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val avail = ((stlFile.length() - 84L) / 50L).coerceAtLeast(0L)
                val recordCount = minOf(rawCount, avail).toInt()
                val triBuf = ByteArray(50)
                val bb = ByteBuffer.wrap(triBuf).order(ByteOrder.LITTLE_ENDIAN)
                BufferedInputStream(FileInputStream(stlFile), 64 * 1024).use { input ->
                    StlUtils.skipFully(input, 84L)
                    repeat(recordCount) {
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
                                welder.addTriangle(x1, y1, z1, x2, y2, z2, x3, y3, z3)
                            }
                        }
                    }
                }
                return welder.build()
            }

            val tri = FloatArray(9)
            var tIdx = 0
            stlFile.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    if (raw.length > 4096 || raw.indexOf('\u0000') >= 0) break
                    val line = raw.trim()
                    if (line.startsWith("vertex", ignoreCase = true) && line.length > 6 && line[6].isWhitespace()) {
                        val parts = line.split(WS_RE)
                        if (parts.size >= 4) {
                            val x = parts[1].toFloatOrNull() ?: continue
                            val y = parts[2].toFloatOrNull() ?: continue
                            val z = parts[3].toFloatOrNull() ?: continue
                            if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
                            tri[tIdx++] = x
                            tri[tIdx++] = y
                            tri[tIdx++] = z
                            if (tIdx == 9) {
                                welder.addTriangle(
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
            return welder.build()
        }

        private val PAINT_ATTR_RE = Regex("""((?:paint_color|mmu_segmentation)=")([0-9A-Fa-f]+)(")""")

        fun remapPaintColorAttr(paintAttr: String, extruderMap: Map<Int, Int>): String {
            if (paintAttr.isBlank() || extruderMap.isEmpty()) return paintAttr
            val s = paintAttr.trim()
            val len = s.length
            val inNibbles = IntArray(len)
            for (k in 0 until len) {
                val v = s[len - 1 - k].digitToIntOrNull(16) ?: return paintAttr
                inNibbles[k] = v
            }

            val outNibbles = ArrayList<Int>(len)
            var idx = 0

            fun visit(): Boolean {
                if (idx >= len) return false
                val n = inNibbles[idx++]
                val splitSides = n and 0x3
                if (splitSides == 0) {
                    var state = (n ushr 2) and 0x3
                    if (state == 3) {
                        if (idx >= len) return false
                        state = 3 + inNibbles[idx++]
                    }
                    if (state == 0) {
                        outNibbles.add(n)
                    } else {
                        val mapped = (extruderMap[state] ?: state).coerceIn(1, 15)
                        if (mapped < 3) {
                            outNibbles.add(mapped shl 2)
                        } else {
                            outNibbles.add(0xC)
                            outNibbles.add(mapped - 3)
                        }
                    }
                    return true
                } else {
                    outNibbles.add(n)
                    val children = splitSides + 1
                    for (c in 0 until children) {
                        if (!visit()) return false
                    }
                    return true
                }
            }

            if (!visit() || idx != len) return paintAttr

            val sb = StringBuilder(outNibbles.size)
            for (i in outNibbles.size - 1 downTo 0) {
                sb.append("0123456789ABCDEF"[outNibbles[i]])
            }
            return sb.toString()
        }

        fun remap3mfPaintColors(src3mf: File, dest3mf: File, extruderMap: Map<Int, Int>) {
            dest3mf.parentFile?.mkdirs()
            val buf = ByteArray(64 * 1024)
            ZipFile(src3mf).use { zip ->
                ZipOutputStream(BufferedOutputStream(FileOutputStream(dest3mf), 64 * 1024)).use { zos ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val outEntry = ZipEntry(entry.name)
                        zos.putNextEntry(outEntry)
                        if (!entry.isDirectory) {
                            if (entry.name.lowercase(Locale.US).endsWith(".model")) {
                                val reader = BufferedReader(InputStreamReader(zip.getInputStream(entry), Charsets.UTF_8), 64 * 1024)
                                val writer = BufferedWriter(OutputStreamWriter(zos, Charsets.UTF_8), 64 * 1024)
                                var line = reader.readLine()
                                while (line != null) {
                                    val updated = if (line.contains("paint_color=") || line.contains("mmu_segmentation=")) {
                                        PAINT_ATTR_RE.replace(line) { m ->
                                            m.groupValues[1] + remapPaintColorAttr(m.groupValues[2], extruderMap) + m.groupValues[3]
                                        }
                                    } else {
                                        line
                                    }
                                    writer.write(updated)
                                    writer.write('\n'.code)
                                    line = reader.readLine()
                                }
                                writer.flush()
                            } else {
                                zip.getInputStream(entry).use { input ->
                                    while (true) {
                                        val r = input.read(buf)
                                        if (r <= 0) break
                                        zos.write(buf, 0, r)
                                    }
                                }
                            }
                        }
                        zos.closeEntry()
                    }
                }
            }
        }

        private fun escapeXmlAttr(value: String): String =
            value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")

        private data class PrePostMetrics(
            val layerCount: Int,
            val maxZ: Double,
            val toolChangeCount: Int,
            val linearMoveCount: Int,
            val arcMoveCount: Int
        )

        private fun scanPrePostProcessMetrics(gcodeFile: File): PrePostMetrics {
            var layerCount = 0
            var sawCommandSinceLastMarker = true
            var maxZ = 0.0
            var lastTool: Int? = null
            var toolChangeCount = 0
            var linearCount = 0
            var arcCount = 0
            var curType = ""

            gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                for (rawLine in lines) {
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty()) continue
                    if (trimmed.startsWith(";")) {
                        when {
                            trimmed.startsWith(";LAYER_CHANGE") || trimmed.startsWith(";LAYER:") -> {
                                if (sawCommandSinceLastMarker) {
                                    layerCount++
                                    sawCommandSinceLastMarker = false
                                }
                            }
                            trimmed.startsWith(";Z:") -> {
                                val z = trimmed.removePrefix(";Z:").trim().toDoubleOrNull()
                                if (z != null && z > maxZ) maxZ = z
                            }
                            trimmed.startsWith(";TYPE:") -> {
                                curType = trimmed.substringAfter(";TYPE:").trim()
                            }
                        }
                        continue
                    }

                    sawCommandSinceLastMarker = true
                    val code = trimmed.substringBefore(';')
                    if (curType != "Custom") {
                        val isLinear = code.startsWith("G1 ")
                        val isArc = code.startsWith("G2 ") || code.startsWith("G3 ")
                        if ((isLinear || isArc) && code.contains('E') && !code.contains("E-")) {
                            if (isArc) arcCount++ else linearCount++
                        }
                    }
                    val match = TOOL_CMD_RE.matchEntire(code.trim())
                    if (match != null) {
                        val tool = match.groupValues[1].toIntOrNull()
                        if (tool != null) {
                            if (lastTool != null && tool != lastTool) {
                                toolChangeCount++
                            }
                            lastTool = tool
                        }
                    }
                }
            }
            return PrePostMetrics(
                layerCount = layerCount,
                maxZ = maxZ,
                toolChangeCount = toolChangeCount,
                linearMoveCount = linearCount,
                arcMoveCount = arcCount
            )
        }

        fun countLayersInGcode(gcodeFile: File): Int = scanPrePostProcessMetrics(gcodeFile).layerCount

        private fun scanGcodeMetrics(gcodeFile: File): Pair<Double, Int> {
            val m = scanPrePostProcessMetrics(gcodeFile)
            return m.maxZ to m.toolChangeCount
        }

        /**
         * Applies alternating-layer toolhead switches ONLY to parts whose original `libslic3r`
         * toolhead has a [MeshPart.virtualMix] in [config]. Solid parts on other toolheads
         * (including the secondary color) remain untouched on every layer.
         */
        fun applyVirtualColorMixToGcode(gcodeFile: File, config: SliceConfig) {
            val m = config.machineProfile
            val toolCount = m.toolheadCount.coerceAtLeast(1)
            val maxToolIdx = toolCount - 1
            val activeMixes = config.parts
                .filterNot { it.isNegativePart }
                .mapNotNull { it.virtualMix }
                .filter { it.primaryToolhead in 0..maxToolIdx && it.secondaryToolhead in 0..maxToolIdx && it.primaryToolhead != it.secondaryToolhead }
                .associateBy { it.primaryToolhead }
            if (activeMixes.isEmpty()) return

            val materials = (0 until toolCount).map { config.toolheadMaterials[it] ?: MaterialPreset.PLA }
            val temps = materials.map { it.nozzleTemp.coerceAtMost(m.maxNozzleTemp) }
            val firstTemps = materials.map { it.firstLayerNozzleTemp.coerceAtMost(m.maxNozzleTemp) }
            val idleTemps = materials.map { it.standbyTemp.coerceAtMost(m.maxNozzleTemp) }
            val retractMm = m.retractLengthToolchangeMm
            val retractFeed = m.retractSpeedMmS * 60

            fun buildSwitchBlock(prevTool: Int, nextTool: Int, layerNum: Int): String {
                if (m.postProcessMode == GcodePostProcessMode.PRUSA_STANDARD) {
                    return "T$nextTool\n"
                }
                val targetTemp = if (layerNum <= 0) firstTemps[nextTool] else temps[nextTool]
                return buildString {
                    if (retractMm > 0.0) {
                        append("G1 E-${"%.2f".format(Locale.US, retractMm)} F$retractFeed\n")
                    }
                    if (prevTool in 0 until toolCount && prevTool != nextTool) {
                        append("M104 T$prevTool S${idleTemps[prevTool]}\n")
                    }
                    append("M104 T$nextTool S$targetTemp\n")
                    append("T$nextTool\n")
                    append("M109 T$nextTool S$targetTemp\n")
                    if (m.pressureAdvance > 0.0) {
                        append("SET_PRESSURE_ADVANCE ADVANCE=${"%.3f".format(Locale.US, m.pressureAdvance).trimEnd('0').trimEnd('.')}\n")
                    }
                    if (retractMm > 0.0) {
                        append("G1 E${"%.2f".format(Locale.US, retractMm)} F$retractFeed\n")
                    }
                }
            }

            val initialTool = primaryToolhead(config)
            var origTool = initialTool
            var emittedTool = initialTool
            var layerIdx = -1
            var pendingLayerSwitch: Int? = null
            val pendingM104Lines = mutableListOf<String>()
            var skipM109Tool = -1
            var inEndGcode = false

            val tmpFile = File(gcodeFile.parentFile, "${gcodeFile.name}.mix.tmp")
            tmpFile.bufferedWriter(Charsets.UTF_8, 64 * 1024).use { out ->
                gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                    for (rawLine in lines) {
                        val trimmed = rawLine.trim()
                        if (trimmed.startsWith(";end_gcode")) {
                            pendingM104Lines.forEach { out.write(it); out.newLine() }
                            pendingM104Lines.clear()
                            inEndGcode = true
                        }
                        if (inEndGcode || layerIdx < 0) {
                            if (!inEndGcode) {
                                val tm = TOOL_CMD_RE.matchEntire(trimmed)
                                if (tm != null) {
                                    tm.groupValues[1].toIntOrNull()?.let { t ->
                                        origTool = t
                                        emittedTool = t
                                    }
                                }
                                if (trimmed.startsWith(";LAYER_CHANGE") || trimmed.startsWith(";LAYER:")) {
                                    layerIdx++
                                    val desired = activeMixes[origTool]?.pickToolheadForLayer(layerIdx) ?: origTool
                                    pendingLayerSwitch = if (desired != emittedTool) desired else null
                                }
                            }
                            out.write(rawLine)
                            out.newLine()
                            continue
                        }

                        // Inside executable layers (layerIdx >= 0):
                        val toolMatch = TOOL_CMD_RE.matchEntire(trimmed)
                        if (toolMatch != null) {
                            pendingM104Lines.clear() // Discard libslic3r's pre-T M104 lines; buildSwitchBlock emits the exact ones
                            pendingLayerSwitch = null
                            val nextOrig = toolMatch.groupValues[1].toIntOrNull()
                            if (nextOrig != null) {
                                origTool = nextOrig
                                skipM109Tool = nextOrig
                                val desired = activeMixes[origTool]?.pickToolheadForLayer(layerIdx) ?: origTool
                                if (desired != emittedTool) {
                                    out.write(buildSwitchBlock(emittedTool, desired, layerIdx))
                                    emittedTool = desired
                                }
                            }
                            continue
                        }

                        if (skipM109Tool >= 0 && trimmed.startsWith("M109 T$skipM109Tool ")) {
                            skipM109Tool = -1
                            continue
                        }
                        if (trimmed.isNotEmpty() && !trimmed.startsWith(";")) {
                            skipM109Tool = -1
                        }

                        if (trimmed.startsWith("M104 T")) {
                            pendingM104Lines.add(rawLine)
                            continue
                        }

                        if (pendingM104Lines.isNotEmpty()) {
                            pendingM104Lines.forEach { out.write(it); out.newLine() }
                            pendingM104Lines.clear()
                        }

                        if (trimmed.startsWith(";LAYER_CHANGE") || trimmed.startsWith(";LAYER:")) {
                            layerIdx++
                            val desired = activeMixes[origTool]?.pickToolheadForLayer(layerIdx) ?: origTool
                            pendingLayerSwitch = if (desired != emittedTool) desired else null
                            out.write(rawLine)
                            out.newLine()
                            continue
                        }

                        if (pendingLayerSwitch != null && trimmed.isNotEmpty() && !trimmed.startsWith(";")) {
                            val next = pendingLayerSwitch!!
                            pendingLayerSwitch = null
                            if (next != emittedTool) {
                                out.write(buildSwitchBlock(emittedTool, next, layerIdx))
                                emittedTool = next
                            }
                        }

                        out.write(rawLine)
                        out.newLine()
                    }
                    pendingM104Lines.forEach { out.write(it); out.newLine() }
                    pendingM104Lines.clear()
                }
            }
            if (tmpFile.exists() && tmpFile.length() > 0) {
                gcodeFile.delete()
                tmpFile.renameTo(gcodeFile)
            }
        }

        private data class TimeCheckpoint(
            val lineIdx: Int,
            val timeSec: Double
        )

        private data class ToolSwitchEvent(
            val switchLineIdx: Int,
            val prevTool: Int,
            val nextTool: Int,
            val timeSec: Double,
            var targetTemp: Int,
            val cooldownLineIdx: Int?
        )

        private fun parseToolAndTempParams(code: String): Pair<Int?, Int?> {
            var tool: Int? = null
            var temp: Int? = null
            val parts = code.trim().split(WS_RE)
            for (i in 1 until parts.size) {
                val p = parts[i]
                if (p.length >= 2) {
                    when (p[0]) {
                        'T' -> tool = p.substring(1).toIntOrNull()
                        'S' -> temp = p.substring(1).toDoubleOrNull()?.toInt()
                    }
                }
            }
            return tool to temp
        }

        private fun parseAxisToken(code: String, axis: Char): Double? {
            var idx = 0
            val len = code.length
            while (idx < len) {
                if (code[idx] == axis && (idx == 0 || code[idx - 1].isWhitespace())) {
                    val start = idx + 1
                    var end = start
                    while (end < len) {
                        val c = code[end]
                        if (c.isDigit() || c == '.' || c == '-') end++ else break
                    }
                    if (end > start) {
                        return code.substring(start, end).toDoubleOrNull()
                    }
                }
                idx++
            }
            return null
        }

        /**
         * Two-pass streaming lookahead optimizer that cuts Creator 5 toolhead switching wait time:
         *  1. Injects non-blocking `M104 T<next> S<target>` ~[preheatLeadSeconds] before each switch
         *     (plus +10s extra lead on a nozzle's first warm-up from cold) so it heats in parallel.
         *  2. Skips standby cooldown on short gaps (`<= preheatLeadSeconds`) so nozzles stay hot.
         *  3. Turns off (`M104 T<prev> S0`) any toolhead after its final print segment.
         */
        fun optimizeToolchangePreheating(
            gcodeFile: File,
            config: SliceConfig,
            preheatLeadSeconds: Double = 20.0
        ) {
            val m = config.machineProfile
            val toolCount = m.toolheadCount.coerceAtLeast(1)
            if (m.postProcessMode == GcodePostProcessMode.PRUSA_STANDARD || toolCount <= 1) return
            if (!gcodeFile.exists() || gcodeFile.length() == 0L) return

            val materials = (0 until toolCount).map { config.toolheadMaterials[it] ?: MaterialPreset.PLA }
            val temps = materials.map { it.nozzleTemp.coerceAtMost(m.maxNozzleTemp) }
            val firstTemps = materials.map { it.firstLayerNozzleTemp.coerceAtMost(m.maxNozzleTemp) }

            val checkpoints = ArrayList<TimeCheckpoint>(512)
            val events = ArrayList<ToolSwitchEvent>(64)

            var pastStartGcode = false
            var inEndGcode = false
            var sawCommandSinceLayerMarker = true
            var layerIdx = -1
            var isAbsoluteXyz = true
            var curX = 0.0
            var curY = 0.0
            var curZ = 0.0
            var curFeedMmPerSec = 50.0
            var cumTimeSec = 0.0
            var activeTool: Int? = null
            var initialTool: Int? = null
            val recentM104ByTool = mutableMapOf<Int, Int>()
            var awaitingM109ForLastEvent = false

            gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                var lineIdx = 0
                for (rawLine in lines) {
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty()) {
                        lineIdx++
                        continue
                    }

                    if (trimmed.startsWith(";")) {
                        when {
                            trimmed.startsWith(";start_gcode end") -> pastStartGcode = true
                            trimmed.startsWith(";end_gcode") || trimmed.startsWith("; prusaslicer_config = begin") -> {
                                inEndGcode = true
                            }
                            trimmed.startsWith(";LAYER_CHANGE") || trimmed.startsWith(";LAYER:") -> {
                                pastStartGcode = true
                                if (sawCommandSinceLayerMarker) {
                                    layerIdx++
                                    sawCommandSinceLayerMarker = false
                                }
                            }
                        }
                        lineIdx++
                        continue
                    }

                    sawCommandSinceLayerMarker = true
                    if (inEndGcode) {
                        lineIdx++
                        continue
                    }

                    val code = trimmed.substringBefore(';').trim()
                    if (code.isEmpty()) {
                        lineIdx++
                        continue
                    }

                    when {
                        code == "G90" -> isAbsoluteXyz = true
                        code == "G91" -> isAbsoluteXyz = false
                        code.startsWith("M104") -> {
                            val (t, _) = parseToolAndTempParams(code)
                            if (t != null && t in 0 until toolCount) {
                                recentM104ByTool[t] = lineIdx
                            }
                        }
                        code.startsWith("M109") -> {
                            if (awaitingM109ForLastEvent && events.isNotEmpty()) {
                                val (t, temp) = parseToolAndTempParams(code)
                                val lastEv = events.last()
                                if (t == lastEv.nextTool && temp != null && temp > 0) {
                                    lastEv.targetTemp = temp
                                }
                                awaitingM109ForLastEvent = false
                            }
                        }
                        else -> {
                            val toolMatch = TOOL_CMD_RE.matchEntire(code)
                            if (toolMatch != null) {
                                val nextTool = toolMatch.groupValues[1].toIntOrNull()
                                if (nextTool != null && nextTool in 0 until toolCount) {
                                    if (!pastStartGcode) {
                                        activeTool = nextTool
                                        if (initialTool == null) initialTool = nextTool
                                    } else {
                                        val prev = activeTool
                                        if (prev != null && prev != nextTool) {
                                            val defaultTarget = if (layerIdx <= 0) firstTemps[nextTool] else temps[nextTool]
                                            events.add(
                                                ToolSwitchEvent(
                                                    switchLineIdx = lineIdx,
                                                    prevTool = prev,
                                                    nextTool = nextTool,
                                                    timeSec = cumTimeSec,
                                                    targetTemp = defaultTarget,
                                                    cooldownLineIdx = recentM104ByTool[prev]
                                                )
                                            )
                                            awaitingM109ForLastEvent = true
                                        }
                                        activeTool = nextTool
                                        if (initialTool == null) initialTool = nextTool
                                    }
                                }
                                recentM104ByTool.clear()
                            } else if (code.startsWith("G0 ") || code.startsWith("G1 ") ||
                                code.startsWith("G2 ") || code.startsWith("G3 ")
                            ) {
                                awaitingM109ForLastEvent = false
                                recentM104ByTool.clear()

                                if (pastStartGcode) {
                                    val fVal = parseAxisToken(code, 'F')
                                    if (fVal != null && fVal > 0.0) {
                                        curFeedMmPerSec = (fVal / 60.0).coerceAtLeast(1.0)
                                    }
                                    val xVal = parseAxisToken(code, 'X')
                                    val yVal = parseAxisToken(code, 'Y')
                                    val zVal = parseAxisToken(code, 'Z')

                                    val dx = if (xVal != null) (if (isAbsoluteXyz) xVal - curX else xVal) else 0.0
                                    val dy = if (yVal != null) (if (isAbsoluteXyz) yVal - curY else yVal) else 0.0
                                    val dz = if (zVal != null) (if (isAbsoluteXyz) zVal - curZ else zVal) else 0.0
                                    if (xVal != null) curX = if (isAbsoluteXyz) xVal else curX + xVal
                                    if (yVal != null) curY = if (isAbsoluteXyz) yVal else curY + yVal
                                    if (zVal != null) curZ = if (isAbsoluteXyz) zVal else curZ + zVal

                                    val dist = sqrt(dx * dx + dy * dy + dz * dz)
                                    if (dist > 1e-6) {
                                        if (checkpoints.isEmpty() || cumTimeSec - checkpoints.last().timeSec >= 0.5) {
                                            checkpoints.add(TimeCheckpoint(lineIdx, cumTimeSec))
                                        }
                                        val overhead = if (code.startsWith("G2 ") || code.startsWith("G3 ")) 1.25 else 1.15
                                        cumTimeSec += (dist / curFeedMmPerSec) * overhead
                                    }
                                }
                            }
                        }
                    }
                    lineIdx++
                }
            }

            if (events.isEmpty() || checkpoints.isEmpty()) return

            val seenTools = mutableSetOf<Int>()
            (initialTool ?: events.first().prevTool).let { seenTools.add(it) }
            val suppressedCooldownForTool = mutableSetOf<Int>()
            val injectBeforeLine = mutableMapOf<Int, MutableList<String>>()
            val replaceLine = mutableMapOf<Int, String?>()

            for (i in events.indices) {
                val ev = events[i]
                val isFirstUse = ev.nextTool !in seenTools
                val wasKeptHot = ev.nextTool in suppressedCooldownForTool
                if (isFirstUse || !wasKeptHot) {
                    val leadSec = if (isFirstUse) preheatLeadSeconds + 10.0 else preheatLeadSeconds
                    val lastParkedIdx = (i - 1 downTo 0).firstOrNull { events[it].prevTool == ev.nextTool }
                    val minAllowedLine = if (lastParkedIdx != null) {
                        events[lastParkedIdx].switchLineIdx + 1
                    } else {
                        checkpoints.first().lineIdx
                    }
                    val cutoffLine = ev.cooldownLineIdx ?: ev.switchLineIdx
                    val targetTime = ev.timeSec - leadSec

                    var chosenCp: TimeCheckpoint? = null
                    var firstValidCp: TimeCheckpoint? = null
                    for (cp in checkpoints) {
                        if (cp.lineIdx < minAllowedLine) continue
                        if (cp.lineIdx >= cutoffLine) break
                        if (firstValidCp == null) firstValidCp = cp
                        if (cp.timeSec >= targetTime) {
                            chosenCp = cp
                            break
                        }
                    }
                    val injectCp = chosenCp ?: firstValidCp
                    if (injectCp != null) {
                        injectBeforeLine.getOrPut(injectCp.lineIdx) { mutableListOf() }.add(
                            "M104 T${ev.nextTool} S${ev.targetTemp} ; preheat T${ev.nextTool} (${leadSec.toInt()}s lookahead)"
                        )
                    }
                }
                seenTools.add(ev.nextTool)
                suppressedCooldownForTool.remove(ev.nextTool)

                val nextUse = (i + 1 until events.size)
                    .firstOrNull { events[it].nextTool == ev.prevTool }
                    ?.let { events[it] }
                if (nextUse == null) {
                    val msg = "M104 T${ev.prevTool} S0 ; tool T${ev.prevTool} finished"
                    if (ev.cooldownLineIdx != null) {
                        replaceLine[ev.cooldownLineIdx] = msg
                    } else {
                        injectBeforeLine.getOrPut(ev.switchLineIdx) { mutableListOf() }.add(msg)
                    }
                } else if (nextUse.timeSec - ev.timeSec <= preheatLeadSeconds) {
                    if (ev.cooldownLineIdx != null) {
                        replaceLine[ev.cooldownLineIdx] = null
                    }
                    suppressedCooldownForTool.add(ev.prevTool)
                }
            }

            if (injectBeforeLine.isEmpty() && replaceLine.isEmpty()) return

            val tmpFile = File(gcodeFile.parentFile, "${gcodeFile.name}.preheat.tmp")
            tmpFile.bufferedWriter(Charsets.UTF_8, 64 * 1024).use { out ->
                gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                    var lineIdx = 0
                    for (rawLine in lines) {
                        injectBeforeLine[lineIdx]?.forEach { injected ->
                            out.write(injected)
                            out.newLine()
                        }
                        if (lineIdx in replaceLine) {
                            val replacement = replaceLine[lineIdx]
                            if (replacement != null) {
                                out.write(replacement)
                                out.newLine()
                            }
                        } else {
                            out.write(rawLine)
                            out.newLine()
                        }
                        lineIdx++
                    }
                }
            }
            if (tmpFile.exists() && tmpFile.length() > 0) {
                gcodeFile.delete()
                tmpFile.renameTo(gcodeFile)
            }
        }

        /**
         * Wraps sliced `libslic3r` G-code with Flash Studio / OrcaSlicer-compatible
         * `; HEADER_BLOCK_START`, `; EXECUTABLE_BLOCK_START`, and `; CONFIG_BLOCK_START`
         * metadata when [MachineProfile.postProcessMode] is [GcodePostProcessMode.FLASHFORGE_ORCA].
         */
        fun postProcessGcode(
            gcodeFile: File,
            config: SliceConfig,
            stats: SliceResult,
            preScannedMetrics: Pair<Double, Int>? = null
        ) {
            val m = config.machineProfile
            if (m.postProcessMode == GcodePostProcessMode.PRUSA_STANDARD) return

            val p = config.printProfile
            val toolCount = m.toolheadCount.coerceAtLeast(1)
            val maxToolIdx = toolCount - 1

            val activeMaterials = config.parts.map {
                config.toolheadMaterials[it.toolhead.coerceIn(0, maxToolIdx)] ?: MaterialPreset.PLA
            }
            val bedTemp = (activeMaterials.maxOfOrNull { it.bedTemp } ?: 60).coerceAtMost(m.maxBedTemp)
            val initialTool = primaryToolhead(config)
            val supportTool = (config.supportToolhead ?: initialTool).coerceIn(0, maxToolIdx)
            val usedToolheads = buildSet {
                config.parts.forEach { part -> addAll(part.effectiveToolheads(maxToolIdx)) }
                if (p.supportMode != SupportMode.NONE) add(supportTool)
            }
            val enablePrimeTower = p.primeTowerEnabled && toolCount > 1 && usedToolheads.size > 1

            val colors = resolveToolheadColors(config)
            val materials = (0 until toolCount).map { config.toolheadMaterials[it] ?: MaterialPreset.PLA }
            val filamentColorsStr = colors.joinToString(";")
            val filamentTypesStr = materials.joinToString(";") { it.displayName }

            val metersByTool = if (stats.filamentUsedMetersByTool.isNotEmpty()) {
                List(toolCount) { idx -> stats.filamentUsedMetersByTool.getOrElse(idx) { 0.0 } }
            } else if (stats.filamentUsedMeters > 0.0) {
                List(toolCount) { idx -> if (idx == initialTool) stats.filamentUsedMeters else 0.0 }
            } else {
                List(toolCount) { 0.0 }
            }
            val mmByTool = metersByTool.map { it * 1000.0 }
            val crossSectionMm2 = Math.PI * 0.875 * 0.875
            val cm3ByTool = mmByTool.map { it * crossSectionMm2 / 1000.0 }
            val gramsByTool = cm3ByTool.mapIndexed { idx, cm3 -> cm3 * materials[idx].densityGPerCm3 }
            val totalGrams = gramsByTool.sum()
            val totalMeters = if (stats.filamentUsedMeters > 0.0) stats.filamentUsedMeters else metersByTool.sum()

            val (scannedMaxZ, toolChangeCount) = preScannedMetrics ?: scanGcodeMetrics(gcodeFile)
            val maxZ = if (scannedMaxZ > 0.0) scannedMaxZ else stats.layerCount * p.layerHeight

            val rawUsed1Based = (0 until toolCount)
                .filter { metersByTool[it] > 0.0 }
                .map { it + 1 }
                .ifEmpty { usedToolheads.sorted().map { it + 1 } }
            val initial1Based = initialTool + 1
            val usedFilaments1Based = if (initial1Based in rawUsed1Based) {
                listOf(initial1Based) + rawUsed1Based.filter { it != initial1Based }
            } else {
                rawUsed1Based
            }

            val timestampUtc = SimpleDateFormat("yyyy-MM-dd 'at' HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())

            val h = stats.estimatedTimeSeconds / 3600
            val min = (stats.estimatedTimeSeconds % 3600) / 60
            val s = stats.estimatedTimeSeconds % 60
            val densityStr = materials.joinToString(",") { "%.2f".format(Locale.US, it.densityGPerCm3) }
            val diameterStr = List(toolCount) { "1.75" }.joinToString(",")
            val header = buildString {
                append("; estimated printing time (normal mode) = 0d ${h}h ${min}m ${s}s\n")
                append("; HEADER_BLOCK_START\n")
                append("; generated by OrcaSlicer 2.5.2 on $timestampUtc\n")
                append("; total layer number: ${stats.layerCount}\n")
                append("; filament_density: $densityStr\n")
                append("; filament_diameter: $diameterStr\n")
                append("; max_z_height: ${"%.2f".format(Locale.US, maxZ)}\n")
                if (usedFilaments1Based.isNotEmpty()) {
                    append("; filament: ${usedFilaments1Based.joinToString(",")}\n")
                }
                append("; filament_colour: $filamentColorsStr\n")
                append("; filament_type: $filamentTypesStr\n")
                append("; HEADER_BLOCK_END\n")
                append("; EXECUTABLE_BLOCK_START\n")
            }

            val singleMmuFlag = if (m.multiMaterialMode == MultiMaterialMode.SINGLE_EXTRUDER_MMU) 1 else 0
            val nozzleDiaStr = List(toolCount) { m.nozzleDiameterMm.toString() }.joinToString(",")
            val nozzleTempsStr = materials.joinToString(",") {
                it.nozzleTemp.coerceAtMost(m.maxNozzleTemp).toString()
            }
            val firstLayerNozzleTempsStr = materials.joinToString(",") {
                it.firstLayerNozzleTemp.coerceAtMost(m.maxNozzleTemp).toString()
            }
            val bedTempStr = List(toolCount) { bedTemp }.joinToString(",")
            val defaultColorStr = ";".repeat((toolCount - 1).coerceAtLeast(0))
            val topShellLayers = ceil(1.0 / p.layerHeight - 1e-6).toInt().coerceAtLeast(3)
            val bottomShellLayers = ceil(0.6 / p.layerHeight - 1e-6).toInt().coerceAtLeast(3)
            val orcaOverrides = linkedMapOf(
                "filament_colour" to filamentColorsStr,
                "extruder_colour" to filamentColorsStr,
                "filament_multi_colour" to filamentColorsStr,
                "default_filament_colour" to defaultColorStr,
                "filament_type" to filamentTypesStr,
                "filament_diameter" to diameterStr,
                "filament_density" to densityStr,
                "filament_vendor" to List(toolCount) { "Generic" }.joinToString(";"),
                "nozzle_diameter" to nozzleDiaStr,
                "nozzle_temperature" to nozzleTempsStr,
                "nozzle_temperature_initial_layer" to firstLayerNozzleTempsStr,
                "temperature" to nozzleTempsStr,
                "hot_plate_temp" to bedTempStr,
                "hot_plate_temp_initial_layer" to bedTempStr,
                "bed_temperature" to bedTempStr,
                "layer_height" to p.layerHeight.toString(),
                "initial_layer_print_height" to p.firstLayerHeight.toString(),
                "wall_loops" to p.wallLineCount.toString(),
                "top_shell_layers" to topShellLayers.toString(),
                "bottom_shell_layers" to bottomShellLayers.toString(),
                "sparse_infill_density" to "${p.infillPercent.coerceIn(0, 100)}%",
                "sparse_infill_pattern" to p.infillPattern.prusaValue,
                "outer_wall_speed" to List(toolCount) { p.outerWallSpeed.toString() }.joinToString(","),
                "inner_wall_speed" to List(toolCount) { p.innerWallSpeed.toString() }.joinToString(","),
                "sparse_infill_speed" to List(toolCount) { p.infillSpeed.toString() }.joinToString(","),
                "internal_solid_infill_speed" to List(toolCount) { p.solidInfillSpeed.toString() }.joinToString(","),
                "top_surface_speed" to List(toolCount) { p.topBottomSpeed.toString() }.joinToString(","),
                "initial_layer_speed" to List(toolCount) { p.firstLayerSpeed.toString() }.joinToString(","),
                "travel_speed" to List(toolCount) { p.travelSpeed.toString() }.joinToString(","),
                "enable_support" to if (p.supportMode != SupportMode.NONE) "1" else "0",
                "brim_type" to if (p.adhesion == AdhesionMode.BRIM) "outer_only" else "no_brim",
                "skirt_loops" to if (p.adhesion == AdhesionMode.SKIRT) "2" else "0",
                "enable_arc_fitting" to "enabled",
                "ooze_prevention" to "0",
                "printable_area" to m.bedShapeString,
                "printable_height" to m.bedHeightMm.toInt().toString(),
                "printer_model" to m.modelName,
                "printer_variant" to m.nozzleDiameterMm.toString(),
                "gcode_flavor" to m.gcodeFlavor,
                "use_relative_e_distances" to if (m.useRelativeE) "1" else "0",
                "single_extruder_multi_material" to singleMmuFlag.toString(),
                "enable_prime_tower" to if (enablePrimeTower) "1" else "0",
                "wipe_tower" to if (enablePrimeTower) "1" else "0",
                "gcode_label_objects" to "0",
                "host_type" to "octoprint",
                "ironing_type" to "no ironing",
                "forge_slicer" to "Forge Mobile Slicer",
                "first_layer_bed_temperature" to bedTemp.toString(),
                "bed_shape" to m.bedShapeString,
                "first_layer_temperature" to materials[initialTool].firstLayerNozzleTemp.coerceAtMost(m.maxNozzleTemp).toString(),
                "first_layer_height" to p.firstLayerHeight.toString()
            )

            val summaryFooter = buildString {
                append("\n")
                if (totalMeters > 0.0) {
                    append("; filament used [mm] = ${mmByTool.joinToString(", ") { "%.2f".format(Locale.US, it) }}\n")
                    append("; filament used [m] = ${"%.3f".format(Locale.US, totalMeters)}\n")
                    append("; filament used [cm3] = ${cm3ByTool.joinToString(", ") { "%.2f".format(Locale.US, it) }}\n")
                    append("; filament used [g] = ${gramsByTool.joinToString(", ") { "%.2f".format(Locale.US, it) }}\n")
                    append("; total filament used [g] = ${"%.2f".format(Locale.US, totalGrams)}\n")
                }
                append("; total filament change = $toolChangeCount\n")
                append("; total layers count = ${stats.layerCount}\n")
                append("; estimated printing time (normal mode) = ${h}h ${min}m ${s}s\n")
            }

            val prusaConfigEntries = linkedMapOf<String, String>()
            val tmpFile = File(gcodeFile.parentFile, "${gcodeFile.name}.tmp")
            tmpFile.bufferedWriter(Charsets.UTF_8, 64 * 1024).use { out ->
                out.write(header)
                var inPrusaConfigBlock = false
                gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                    for (rawLine in lines) {
                        val trimmed = rawLine.trim()
                        if (trimmed == "; prusaslicer_config = begin") {
                            inPrusaConfigBlock = true
                            continue
                        }
                        if (inPrusaConfigBlock) {
                            if (trimmed == "; prusaslicer_config = end") {
                                inPrusaConfigBlock = false
                            } else if (trimmed.startsWith(";")) {
                                val eqIdx = trimmed.indexOf('=')
                                if (eqIdx > 1) {
                                    val key = trimmed.substring(1, eqIdx).trim()
                                    val value = trimmed.substring(eqIdx + 1).trim()
                                    if (key.isNotEmpty()) {
                                        prusaConfigEntries[key] = value
                                    }
                                }
                            }
                            continue
                        }
                        if (trimmed.startsWith("; generated by ") ||
                            trimmed.startsWith("; filament used [") ||
                            trimmed.startsWith("; total filament used") ||
                            trimmed.startsWith("; estimated printing time (normal mode) =") ||
                            trimmed.startsWith("; estimated first layer printing time")
                        ) {
                            continue
                        }
                        out.write(rawLine)
                        out.newLine()
                    }
                }
                out.write("; EXECUTABLE_BLOCK_END\n")
                val configBlock = buildString {
                    append("\n; CONFIG_BLOCK_START\n")
                    for ((k, v) in prusaConfigEntries) {
                        if (k !in orcaOverrides && k !in ORCA_INCOMPATIBLE_PRUSA_KEYS) {
                            append("; $k = $v\n")
                        }
                    }
                    for ((k, v) in orcaOverrides) {
                        append("; $k = $v\n")
                    }
                    append("; CONFIG_BLOCK_END\n")
                }
                out.write(configBlock)
                out.write(summaryFooter)
            }
            if (tmpFile.exists() && tmpFile.length() > 0) {
                gcodeFile.delete()
                tmpFile.renameTo(gcodeFile)
            }
        }
    }

    fun ensureInitialized(): Result<Unit> = synchronized(initLock) {
        runCatching {
            if (!initialized || !Native.isInitialized()) {
                ForgeSlicer.init(context.applicationContext)
                initialized = true
            }
        }
    }

    suspend fun slice(
        config: SliceConfig,
        outputGcode: File,
        source3mfFile: File? = null,
        transform: PartTransform = PartTransform(),
        onProgress: (SliceProgress) -> Unit = {}
    ): Result<SliceResult> = withContext(Dispatchers.IO) {
        runCatching {
            ensureInitialized().getOrThrow()

            val m = config.machineProfile
            val toolCount = m.toolheadCount.coerceAtLeast(1)

            onProgress(SliceProgress("Loading 3D model into PrusaSlicer...", 0.04f))
            val slicerConfig = buildPrusaProfile(config).toSlicerConfig()

            val tempAssemblyFile = File(
                outputGcode.parentFile ?: context.cacheDir,
                "_assembly_${System.currentTimeMillis()}.3mf"
            )
            val tempRemapped3mf = File(
                outputGcode.parentFile ?: context.cacheDir,
                "_remapped_${System.currentTimeMillis()}.3mf"
            )

            var model: SlicerModel? = null
            try {
                if (source3mfFile != null && source3mfFile.exists()) {
                    val maxToolIdx = (toolCount - 1).coerceAtLeast(0)
                    val paintRemap = config.parts
                        .filter { it.isPaintedInlay && it.sourcePaintExtruder != null }
                        .mapNotNull { part ->
                            val srcExt = part.sourcePaintExtruder!!
                            val dstExt = part.toolhead.coerceIn(0, maxToolIdx) + 1
                            if (srcExt != dstExt) srcExt to dstExt else null
                        }
                        .toMap()

                    val nativeInput3mf = if (paintRemap.isNotEmpty()) {
                        remap3mfPaintColors(source3mfFile, tempRemapped3mf, paintRemap)
                        tempRemapped3mf
                    } else {
                        source3mfFile
                    }

                    val nativeModel = ForgeSlicer.loadModel(nativeInput3mf)
                    val objects = nativeModel.objects
                    val hasNativeFeatures = objects.any { obj ->
                        obj.parts.any { it.hasPaintColor() || it.type != SlicerModel.PartType.MODEL_PART }
                    }
                    val hasRotOrScale = transform.rotX != 0f || transform.rotY != 0f ||
                        transform.rotZ != 0f || transform.scalePercent != 100f

                    if (hasRotOrScale && !hasNativeFeatures && nativeModel.objectCount > 1) {
                        // Multi-object non-painted .3mf with rotation/scale: fall back to baked assembly
                        // so all objects rotate coherently around their shared assembly pivot.
                        nativeModel.close()
                    } else {
                        applyToolheadsToNativeModel(nativeModel, objects, config.parts, toolCount)
                        applyTransformAndCenterOnBed(nativeModel, transform, m)
                        model = nativeModel
                    }
                }

                if (model == null) {
                    writeAssembly3mf(config.parts, tempAssemblyFile, maxToolheads = toolCount)
                    model = ForgeSlicer.loadModel(tempAssemblyFile)
                }

                coroutineContext.ensureActive()
                onProgress(SliceProgress("Slicing...", 0.08f))

                val nativeResult = ForgeSlicer.slice(
                    model,
                    slicerConfig,
                    outputGcode,
                    SliceProgressListener { pct, stage ->
                        if (coroutineContext.isActive) {
                            val mapped = (0.08f + (pct.coerceIn(0, 100) / 100f) * 0.87f).coerceIn(0.08f, 0.95f)
                            val label = stage?.takeIf { it.isNotBlank() } ?: "Slicing..."
                            onProgress(SliceProgress(label, mapped))
                        }
                    }
                )

                if (!coroutineContext.isActive) {
                    outputGcode.delete()
                    coroutineContext.ensureActive()
                }

                onProgress(SliceProgress("Formatting G-code...", 0.97f))
                applyVirtualColorMixToGcode(outputGcode, config)
                optimizeToolchangePreheating(outputGcode, config)
                val preMetrics = scanPrePostProcessMetrics(outputGcode)
                val layerCount = preMetrics.layerCount
                val mmPerTool = nativeResult.usedFilamentMmPerExtruder
                val metersByTool = List(toolCount) { idx ->
                    (mmPerTool.getOrElse(idx) { 0.0 }) / 1000.0
                }
                val totalMeters = (nativeResult.totalUsedFilamentMm / 1000.0).let { total ->
                    if (total > 0.0) total else metersByTool.sum()
                }
                val baseStats = SliceResult(
                    gcodeFile = outputGcode,
                    estimatedTimeSeconds = nativeResult.estimatedTimeSeconds.toInt().coerceAtLeast(0),
                    filamentUsedMeters = totalMeters,
                    layerCount = layerCount,
                    filamentUsedMetersByTool = metersByTool
                )

                postProcessGcode(
                    outputGcode,
                    config,
                    baseStats,
                    preScannedMetrics = preMetrics.maxZ to preMetrics.toolChangeCount
                )
                val analysis = ModelComplexityAnalyzer.fromCounts(
                    fileSizeBytes = outputGcode.length(),
                    layerCount = layerCount,
                    linearCount = preMetrics.linearMoveCount,
                    arcCount = preMetrics.arcMoveCount
                )
                val stats = baseStats.copy(gcodeAnalysis = analysis)
                onProgress(SliceProgress("Done", 1.0f))
                stats
            } finally {
                model?.close()
                tempAssemblyFile.delete()
                tempRemapped3mf.delete()
            }
        }
    }

    private fun applyToolheadsToNativeModel(
        model: SlicerModel,
        objects: List<SlicerModel.ModelObjectInfo>,
        uiParts: List<MeshPart>,
        maxToolheads: Int
    ) {
        val modelUiParts = uiParts.filterNot { it.isPaintedInlay || it.isNegativePart }
        if (modelUiParts.isEmpty()) return
        val maxToolIdx = (maxToolheads - 1).coerceAtLeast(0)

        val availableByName = modelUiParts.groupBy { it.name }.mapValues { it.value.toMutableList() }
        var seqIdx = 0
        for (obj in objects) {
            for (part in obj.parts) {
                if (part.type != SlicerModel.PartType.MODEL_PART) continue
                val matched = availableByName[part.name]?.removeFirstOrNull()
                    ?: modelUiParts.getOrNull(seqIdx)
                seqIdx++
                if (matched != null) {
                    model.setPartExtruder(obj.index, part.volumeIndex, matched.toolhead.coerceIn(0, maxToolIdx) + 1)
                }
            }
        }
    }

    private fun applyTransformAndCenterOnBed(
        model: SlicerModel,
        transform: PartTransform,
        machine: MachineProfile
    ) {
        val count = model.objectCount
        if (transform.scalePercent != 100f) {
            val s = transform.scaleFactor.toDouble()
            for (i in 0 until count) {
                model.scaleObject(i, s, s, s)
            }
        }
        if (transform.rotX != 0f || transform.rotY != 0f || transform.rotZ != 0f) {
            val rx = Math.toRadians(transform.rotX.toDouble())
            val ry = Math.toRadians(transform.rotY.toDouble())
            val rz = Math.toRadians(transform.rotZ.toDouble())
            for (i in 0 until count) {
                model.rotateObject(i, rx, ry, rz)
            }
        }

        val bb = model.globalBoundingBox
        if (bb.size >= 6) {
            val sizeX = (bb[3] - bb[0]).toFloat()
            val sizeY = (bb[4] - bb[1]).toFloat()
            val halfW = machine.bedCenterX
            val halfD = machine.bedCenterY
            val maxOffX = (halfW - sizeX / 2f - 2f).coerceAtLeast(0f)
            val maxOffY = (halfD - sizeY / 2f - 2f).coerceAtLeast(0f)
            val clampedX = transform.offsetX.coerceIn(-maxOffX, maxOffX).toDouble()
            val clampedY = transform.offsetY.coerceIn(-maxOffY, maxOffY).toDouble()
            val cx = (bb[0] + bb[3]) / 2.0
            val cy = (bb[1] + bb[4]) / 2.0
            val minZ = bb[2]
            model.translateAll(halfW - cx + clampedX, halfD - cy + clampedY, -minZ)
        }
    }
}
