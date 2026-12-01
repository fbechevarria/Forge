package com.forge.creator5.slicer

import android.content.Context
import com.forge.slicer.ForgeSlicer
import com.forge.slicer.SlicerConfig as NativeSlicerConfig
import com.forge.slicer.SlicerModel
import com.forge.slicer.SliceProgressListener
import ru.ytkab0bp.slicebeam.slic3r.Native
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

data class ToolheadProfile(
    val index: Int,
    val colorHex: String,
    val materialType: String,
    val nozzleTemp: Int,
    val firstLayerNozzleTemp: Int,
    val bedTemp: Int,
    val firstLayerBedTemp: Int,
    val idleTemp: Int,
    val densityGPerCm3: Double,
    val fanSpeed: Int
)

data class Creator5PrusaProfile(
    val printerOptions: Map<String, String>,
    val printOptions: Map<String, String>,
    val toolheads: List<ToolheadProfile>
) {
    /**
     * Converts this pure-Kotlin profile into a native [NativeSlicerConfig] for `libslic3r`.
     * Note: [NativeSlicerConfig.toMergedIniString] touches JNI (`PrintConfigDef`), so this
     * conversion is intentionally separated from [ForgeSlicerRunner.buildCreator5Profile].
     */
    fun toSlicerConfig(): NativeSlicerConfig {
        val cfg = NativeSlicerConfig.createMultiToolheadDefault(4)
            .setBedSize(256.0, 256.0, 256.0)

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
                .setNozzleDiameter(0.4)
                .setFilamentDiameter(1.75)
                .setDensity(th.densityGPerCm3)
                .setNozzleTemp(th.nozzleTemp)
                .setFirstLayerNozzleTemp(th.firstLayerNozzleTemp)
                .setBedTemp(th.bedTemp)
                .setFirstLayerBedTemp(th.firstLayerBedTemp)
                .setIdleTemp(th.idleTemp)
                .setExtraOption("min_fan_speed", th.fanSpeed.toString())
                .setExtraOption("max_fan_speed", th.fanSpeed.toString())
                .setExtraOption("bridge_fan_speed", "100")
                .setExtraOption("disable_fan_first_layers", "2")
                .setExtraOption("full_fan_speed_layer", "3")
        }
        return cfg
    }
}

/**
 * Invokes the SliceBeam / PrusaSlicer native Android engine (`libslic3r` via `com.forge.slicer`)
 * configured for the 4-toolhead FlashForge Creator 5 (`256 x 256 x 256 mm`).
 */
class ForgeSlicerRunner(private val context: Context) {

    companion object {
        private val HEX_COLOR_RE = Regex("^[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$")
        private val WS_RE = Regex("\\s+")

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

        fun resolveToolheadColors(config: SliceConfig): List<String> =
            (0..3).map { t ->
                normalizeHexColor(config.toolheadColors[t])
                    ?: normalizeHexColor(
                        config.parts.firstOrNull { it.toolhead == t && !it.sourceColorHex.isNullOrBlank() }?.sourceColorHex
                    )
                    ?: DEFAULT_TOOLHEAD_COLORS[t]
            }

        /**
         * Canonical starting toolhead (0-based `0..3` for `T0..T3`), matching the lowest
         * assigned part toolhead.
         */
        fun primaryToolhead(config: SliceConfig): Int =
            config.parts.minOfOrNull { it.toolhead.coerceIn(0, 3) } ?: 0

        /**
         * Pure JVM-testable builder producing the exact PrusaSlicer (`libslic3r`) machine,
         * print, and 4-toolhead filament options for the FlashForge Creator 5.
         */
        fun buildCreator5Profile(config: SliceConfig): Creator5PrusaProfile {
            require(config.parts.isNotEmpty()) { "At least one mesh part is required to slice." }

            val q = config.quality
            val activeMaterials = config.parts.map { config.toolheadMaterials[it.toolhead] ?: MaterialPreset.PLA }
            val bedTemp = activeMaterials.maxOf { it.bedTemp }
            val primaryTool = primaryToolhead(config)
            val supportTool = (config.supportToolhead ?: primaryTool).coerceIn(0, 3)
            val usedToolheads = buildSet {
                config.parts.forEach { add(it.toolhead.coerceIn(0, 3)) }
                if (config.supportMode != SupportMode.NONE) add(supportTool)
            }
            val enablePrimeTower = config.primeTowerEnabled && usedToolheads.size > 1

            val infillPct = config.infillPercent.coerceIn(0, 100)
            val topLayers = ceil(1.0 / q.layerHeight - 1e-6).toInt().coerceAtLeast(3)
            val bottomLayers = ceil(0.8 / q.layerHeight - 1e-6).toInt().coerceAtLeast(3)

            val startGcode = listOf(
                ";start_gcode",
                "M140 S[first_layer_bed_temperature]",
                "M106 P101 S0 ; L+R_PLA_Turbo_Fan_0-255",
                "M106 P2 S0 ; Center_Fresh_Air_Input_Fan",
                "M191 S0 ; Chamber temp",
                "M106 S0 ; Model_Fan",
                "M106 P3 S0 ; Filter_Unit_Fan",
                "M104 T[initial_extruder] S{first_layer_temperature[initial_extruder]}",
                "M190 S[first_layer_bed_temperature]",
                "G90",
                "M83",
                "G1 Z5 F2400",
                "T[initial_extruder]",
                "M109 T[initial_extruder] S{first_layer_temperature[initial_extruder]}",
                "G1 X256 Y0 Z0.2 F6000",
                "G1 E5 F300",
                "G1 X216 E10 F300",
                ";start_gcode end",
                "G90",
                "G21",
                "M83",
                "SET_PRESSURE_ADVANCE ADVANCE=0.025"
            ).joinToString("\n")

            val endGcode = listOf(
                ";end_gcode",
                "M83",
                "G1 X150 Y150 E-1.2 F12000",
                "M104 T0 S0",
                "M104 T1 S0",
                "M104 T2 S0",
                "M104 T3 S0",
                "M140 S0",
                "M106 S0",
                "M106 P2 S0",
                "M106 P101 S0"
            ).joinToString("\n")

            val printerOptions = linkedMapOf(
                "printer_technology" to "FFF",
                "bed_shape" to "0x0,256x0,256x256,0x256",
                "max_print_height" to "256",
                "binary_gcode" to "0",
                "gcode_flavor" to "klipper",
                "single_extruder_multi_material" to "0",
                "use_relative_e_distances" to "1",
                "z_offset" to "0",
                "min_layer_height" to "0.08",
                "max_layer_height" to "0.32",
                "retract_length" to "0.8",
                "retract_lift" to "0.4",
                "retract_speed" to "30",
                "deretract_speed" to "30",
                "retract_before_travel" to "2",
                "retract_length_toolchange" to "1.2",
                "retract_restart_extra_toolchange" to "0",
                "machine_limits_usage" to "time_estimate_only",
                "machine_max_feedrate_x" to "600",
                "machine_max_feedrate_y" to "600",
                "machine_max_feedrate_z" to "20",
                "machine_max_feedrate_e" to "30",
                "machine_max_acceleration_x" to "20000",
                "machine_max_acceleration_y" to "20000",
                "machine_max_acceleration_z" to "300",
                "machine_max_acceleration_e" to "5000",
                "machine_max_acceleration_extruding" to "5000",
                "machine_max_acceleration_retracting" to "5000",
                "machine_max_acceleration_travel" to "10000",
                "machine_max_jerk_x" to "9",
                "machine_max_jerk_y" to "9",
                "machine_max_jerk_z" to "3",
                "machine_max_jerk_e" to "2.5",
                "before_layer_gcode" to ";LAYER_CHANGE\n;Z:[layer_z]\n;HEIGHT:[layer_height]",
                "start_gcode" to startGcode,
                "toolchange_gcode" to "T[next_extruder]",
                "end_gcode" to endGcode
            )

            val printOptions = linkedMapOf(
                "layer_height" to q.layerHeight.toString(),
                "first_layer_height" to "0.2",
                "perimeters" to q.wallLineCount.toString(),
                "top_solid_layers" to topLayers.toString(),
                "bottom_solid_layers" to bottomLayers.toString(),
                "seam_position" to "aligned",
                "fill_density" to "$infillPct%",
                "fill_pattern" to "gyroid",
                "perimeter_speed" to q.innerWallSpeed.toString(),
                "external_perimeter_speed" to q.outerWallSpeed.toString(),
                "infill_speed" to q.infillSpeed.toString(),
                "solid_infill_speed" to q.topBottomSpeed.toString(),
                "top_solid_infill_speed" to q.topBottomSpeed.toString(),
                "first_layer_speed" to q.firstLayerSpeed.toString(),
                "travel_speed" to q.travelSpeed.toString(),
                "bridge_speed" to "25",
                "bridge_flow_ratio" to "0.85",
                "default_acceleration" to "5000",
                "perimeter_acceleration" to "4000",
                "external_perimeter_acceleration" to "2500",
                "infill_acceleration" to "7000",
                "first_layer_acceleration" to "1500",
                "travel_acceleration" to "10000",
                "support_material_extruder" to (supportTool + 1).toString(),
                "support_material_interface_extruder" to (supportTool + 1).toString(),
                "wipe_tower" to if (enablePrimeTower) "1" else "0",
                "wipe_tower_x" to "205",
                "wipe_tower_y" to "205",
                "wipe_tower_width" to "35",
                "wipe_tower_brim_width" to "3"
            )

            when (config.adhesion) {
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

            if (config.supportMode != SupportMode.NONE) {
                printOptions["support_material"] = "1"
                printOptions["support_material_auto"] = "1"
                printOptions["support_material_buildplate_only"] =
                    if (config.supportMode == SupportMode.BUILDPLATE) "1" else "0"
                printOptions["support_material_style"] =
                    if (config.supportStructure == SupportStructure.TREE) "organic" else "grid"
                printOptions["support_material_contact_distance"] = "0.2"
                printOptions["support_material_xy_spacing"] = "0.6"
                printOptions["support_material_interface_layers"] = "3"
                printOptions["support_material_interface_spacing"] = "0.2"
                printOptions["support_material_spacing"] = "2.5"
            } else {
                printOptions["support_material"] = "0"
            }

            val colors = resolveToolheadColors(config)
            val toolheads = (0..3).map { t ->
                val mat = config.toolheadMaterials[t] ?: MaterialPreset.PLA
                ToolheadProfile(
                    index = t,
                    colorHex = colors[t],
                    materialType = mat.displayName,
                    nozzleTemp = mat.nozzleTemp,
                    firstLayerNozzleTemp = mat.nozzleTemp,
                    bedTemp = bedTemp,
                    firstLayerBedTemp = bedTemp,
                    idleTemp = mat.standbyTemp,
                    densityGPerCm3 = mat.densityGPerCm3,
                    fanSpeed = mat.fanSpeed
                )
            }

            return Creator5PrusaProfile(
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
        fun writeAssembly3mf(parts: List<MeshPart>, dest3mf: File) {
            require(parts.isNotEmpty()) { "At least one mesh part is required." }
            dest3mf.parentFile?.mkdirs()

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
                append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                append("<config>\n")
                append("  <object id=\"1000\">\n")
                append("    <metadata key=\"name\" value=\"ForgeAssembly\"/>\n")
                append("    <metadata key=\"extruder\" value=\"${primaryToolheadFromParts(parts) + 1}\"/>\n")
                parts.forEachIndexed { i, part ->
                    val partId = i + 1
                    val safeName = escapeXmlAttr(part.name.ifBlank { "part_$partId" })
                    val extruder1Based = part.toolhead.coerceIn(0, 3) + 1
                    append("    <part id=\"$partId\" subtype=\"normal_part\">\n")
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
                val writer = java.io.BufferedWriter(java.io.OutputStreamWriter(zos, Charsets.UTF_8), 64 * 1024)
                writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                writer.write("<model xmlns=\"http://schemas.microsoft.com/3dmanufacturing/core/2015/02\" unit=\"millimeter\">\n")
                writer.write("  <resources>\n")
                parts.forEachIndexed { idx, part ->
                    val partId = idx + 1
                    writer.write("    <object id=\"$partId\" type=\"model\">\n")
                    writer.write("      <mesh>\n")
                    writer.write("        <vertices>\n")
                    val triCount = streamStlVerticesTo3mf(part.stlFile, writer)
                    writer.write("        </vertices>\n")
                    writer.write("        <triangles>\n")
                    for (t in 0 until triCount) {
                        val v = t * 3
                        writer.write("          <triangle v1=\"$v\" v2=\"${v + 1}\" v3=\"${v + 2}\"/>\n")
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

        private fun primaryToolheadFromParts(parts: List<MeshPart>): Int =
            parts.minOfOrNull { it.toolhead.coerceIn(0, 3) } ?: 0

        private fun writeTextEntry(zos: ZipOutputStream, name: String, text: String) {
            zos.putNextEntry(ZipEntry(name))
            zos.write(text.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        private fun streamStlVerticesTo3mf(stlFile: File, writer: java.io.Writer): Int {
            val summary = StlUtils.inspect(stlFile)
            if (summary.isBinary) {
                val triCount = summary.triangleCount
                val triBuf = ByteArray(50)
                val bb = ByteBuffer.wrap(triBuf).order(ByteOrder.LITTLE_ENDIAN)
                var written = 0
                BufferedInputStream(FileInputStream(stlFile), 64 * 1024).use { input ->
                    input.skip(84)
                    repeat(triCount) {
                        var offset = 0
                        while (offset < 50) {
                            val r = input.read(triBuf, offset, 50 - offset)
                            if (r <= 0) break
                            offset += r
                        }
                        if (offset == 50) {
                            for (v in 0 until 3) {
                                val base = 12 + v * 12
                                val x = bb.getFloat(base)
                                val y = bb.getFloat(base + 4)
                                val z = bb.getFloat(base + 8)
                                writer.write("          <vertex x=\"$x\" y=\"$y\" z=\"$z\"/>\n")
                            }
                            written++
                        }
                    }
                }
                return written
            }

            var vertexCount = 0
            stlFile.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.startsWith("vertex ")) {
                        val parts = line.split(WS_RE)
                        if (parts.size >= 4) {
                            val x = parts[1].toFloatOrNull() ?: continue
                            val y = parts[2].toFloatOrNull() ?: continue
                            val z = parts[3].toFloatOrNull() ?: continue
                            writer.write("          <vertex x=\"$x\" y=\"$y\" z=\"$z\"/>\n")
                            vertexCount++
                        }
                    }
                }
            }
            return vertexCount / 3
        }

        private fun escapeXmlAttr(value: String): String =
            value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")

        fun countLayersInGcode(gcodeFile: File): Int {
            var count = 0
            gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                for (line in lines) {
                    val trimmed = line.trim()
                    if (trimmed.startsWith(";LAYER_CHANGE") || trimmed.startsWith(";LAYER:")) {
                        count++
                    }
                }
            }
            return count
        }

        /**
         * Wraps sliced `libslic3r` G-code with Flash Studio / OrcaSlicer-compatible
         * `; HEADER_BLOCK_START`, `; EXECUTABLE_BLOCK_START`, and `; CONFIG_BLOCK_START`
         * metadata so Creator 5 thumbnails/filament bars and external G-code viewers
         * display accurate multi-color toolhead usage.
         */
        fun postProcessCreator5Gcode(gcodeFile: File, config: SliceConfig, stats: SliceResult) {
            val activeMaterials = config.parts.map { config.toolheadMaterials[it.toolhead] ?: MaterialPreset.PLA }
            val bedTemp = activeMaterials.maxOfOrNull { it.bedTemp } ?: 60
            val initialTool = primaryToolhead(config)
            val supportTool = (config.supportToolhead ?: initialTool).coerceIn(0, 3)
            val usedToolheads = buildSet {
                config.parts.forEach { add(it.toolhead.coerceIn(0, 3)) }
                if (config.supportMode != SupportMode.NONE) add(supportTool)
            }
            val enablePrimeTower = config.primeTowerEnabled && usedToolheads.size > 1

            val colors = resolveToolheadColors(config)
            val materials = (0..3).map { config.toolheadMaterials[it] ?: MaterialPreset.PLA }
            val filamentColorsStr = colors.joinToString(";")
            val filamentTypesStr = materials.joinToString(";") { it.displayName }

            val metersByTool = if (stats.filamentUsedMetersByTool.isNotEmpty()) {
                List(4) { idx -> stats.filamentUsedMetersByTool.getOrElse(idx) { 0.0 } }
            } else if (stats.filamentUsedMeters > 0.0) {
                List(4) { idx -> if (idx == initialTool) stats.filamentUsedMeters else 0.0 }
            } else {
                List(4) { 0.0 }
            }
            val mmByTool = metersByTool.map { it * 1000.0 }
            val crossSectionMm2 = Math.PI * 0.875 * 0.875
            val cm3ByTool = mmByTool.map { it * crossSectionMm2 / 1000.0 }
            val gramsByTool = cm3ByTool.mapIndexed { idx, cm3 -> cm3 * materials[idx].densityGPerCm3 }
            val totalGrams = gramsByTool.sum()
            val totalMeters = if (stats.filamentUsedMeters > 0.0) stats.filamentUsedMeters else metersByTool.sum()

            val h = stats.estimatedTimeSeconds / 3600
            val m = (stats.estimatedTimeSeconds % 3600) / 60
            val s = stats.estimatedTimeSeconds % 60
            val header = buildString {
                append("; estimated printing time (normal mode) = 0d ${h}h ${m}m ${s}s\n")
                append("; HEADER_BLOCK_START\n")
                append("; generated by Forge Mobile Slicer (PrusaSlicer)\n")
                append("; total layer number: ${stats.layerCount}\n")
                append("; filament_diameter: 1.75,1.75,1.75,1.75\n")
                append("; filament_colour: $filamentColorsStr\n")
                append("; filament_type: $filamentTypesStr\n")
                if (totalMeters > 0.0) {
                    append("; filament used [mm] = ${mmByTool.joinToString(", ") { "%.2f".format(Locale.US, it) }}\n")
                    append("; filament used [m] = ${"%.3f".format(Locale.US, totalMeters)}\n")
                    append("; filament used [cm3] = ${cm3ByTool.joinToString(", ") { "%.2f".format(Locale.US, it) }}\n")
                    append("; filament used [g] = ${gramsByTool.joinToString(", ") { "%.2f".format(Locale.US, it) }}\n")
                    append("; total filament used [g] = ${"%.2f".format(Locale.US, totalGrams)}\n")
                }
                append("; HEADER_BLOCK_END\n")
                append("; EXECUTABLE_BLOCK_START\n")
            }

            val configBlock = buildString {
                append("\n; CONFIG_BLOCK_START\n")
                append("; filament_colour = $filamentColorsStr\n")
                append("; extruder_colour = $filamentColorsStr\n")
                append("; filament_type = $filamentTypesStr\n")
                append("; filament_diameter = 1.75,1.75,1.75,1.75\n")
                append("; filament_density = ${materials.joinToString(",") { "%.2f".format(Locale.US, it.densityGPerCm3) }}\n")
                append("; nozzle_diameter = 0.4,0.4,0.4,0.4\n")
                append("; nozzle_temperature = ${materials.joinToString(",") { it.nozzleTemp.toString() }}\n")
                append("; nozzle_temperature_initial_layer = ${materials.joinToString(",") { it.nozzleTemp.toString() }}\n")
                append("; hot_plate_temp = ${List(4) { bedTemp }.joinToString(",")}\n")
                append("; hot_plate_temp_initial_layer = ${List(4) { bedTemp }.joinToString(",")}\n")
                append("; bed_temperature = ${List(4) { bedTemp }.joinToString(",")}\n")
                append("; first_layer_bed_temperature = ${List(4) { bedTemp }.joinToString(",")}\n")
                append("; layer_height = ${config.quality.layerHeight}\n")
                append("; initial_layer_print_height = 0.2\n")
                append("; printable_area = 0x0,256x0,256x256,0x256\n")
                append("; printable_height = 256\n")
                append("; printer_model = FlashForge Creator 5\n")
                append("; gcode_flavor = klipper\n")
                append("; use_relative_e_distances = 1\n")
                append("; single_extruder_multi_material = 0\n")
                append("; enable_prime_tower = ${if (enablePrimeTower) 1 else 0}\n")
                append("; CONFIG_BLOCK_END\n")
            }

            val tmpFile = File(gcodeFile.parentFile, "${gcodeFile.name}.tmp")
            tmpFile.bufferedWriter(Charsets.UTF_8, 64 * 1024).use { out ->
                out.write(header)
                gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                    for (rawLine in lines) {
                        out.write(rawLine)
                        out.newLine()
                    }
                }
                out.write("; EXECUTABLE_BLOCK_END\n")
                out.write(configBlock)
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

            onProgress(SliceProgress("Loading 3D model into PrusaSlicer...", 0.04f))
            val slicerConfig = buildCreator5Profile(config).toSlicerConfig()

            val tempAssemblyFile = File(
                outputGcode.parentFile ?: context.cacheDir,
                "_assembly_${System.currentTimeMillis()}.3mf"
            )

            var model: SlicerModel? = null
            try {
                if (source3mfFile != null && source3mfFile.exists()) {
                    val nativeModel = ForgeSlicer.loadModel(source3mfFile)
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
                        applyToolheadsToNativeModel(nativeModel, objects, config.parts)
                        applyTransformAndCenterOnBed(nativeModel, transform)
                        model = nativeModel
                    }
                }

                if (model == null) {
                    writeAssembly3mf(config.parts, tempAssemblyFile)
                    val loaded = ForgeSlicer.loadModel(tempAssemblyFile)
                    applyToolheadsToNativeModel(loaded, loaded.objects, config.parts)
                    model = loaded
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

                onProgress(SliceProgress("Formatting Creator 5 G-code...", 0.97f))
                val layerCount = countLayersInGcode(outputGcode)
                val mmPerTool = nativeResult.usedFilamentMmPerExtruder
                val metersByTool = List(4) { idx ->
                    (mmPerTool.getOrElse(idx) { 0.0 }) / 1000.0
                }
                val totalMeters = (nativeResult.totalUsedFilamentMm / 1000.0).let { total ->
                    if (total > 0.0) total else metersByTool.sum()
                }
                val stats = SliceResult(
                    gcodeFile = outputGcode,
                    estimatedTimeSeconds = nativeResult.estimatedTimeSeconds.toInt().coerceAtLeast(0),
                    filamentUsedMeters = totalMeters,
                    layerCount = layerCount,
                    filamentUsedMetersByTool = metersByTool
                )

                postProcessCreator5Gcode(outputGcode, config, stats)
                onProgress(SliceProgress("Done", 1.0f))
                stats
            } finally {
                model?.close()
                tempAssemblyFile.delete()
            }
        }
    }

    private fun applyToolheadsToNativeModel(
        model: SlicerModel,
        objects: List<SlicerModel.ModelObjectInfo>,
        uiParts: List<MeshPart>
    ) {
        val modelUiParts = uiParts.filterNot { it.isPaintedInlay }
        if (modelUiParts.isEmpty()) return

        val availableByName = modelUiParts.groupBy { it.name }.mapValues { it.value.toMutableList() }
        var seqIdx = 0
        for (obj in objects) {
            for (part in obj.parts) {
                if (part.type != SlicerModel.PartType.MODEL_PART) continue
                val matched = availableByName[part.name]?.removeFirstOrNull()
                    ?: modelUiParts.getOrNull(seqIdx)
                seqIdx++
                if (matched != null) {
                    model.setPartExtruder(obj.index, part.volumeIndex, matched.toolhead.coerceIn(0, 3) + 1)
                }
            }
        }
    }

    private fun applyTransformAndCenterOnBed(model: SlicerModel, transform: PartTransform) {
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
            val maxOffX = (128f - sizeX / 2f - 2f).coerceAtLeast(0f)
            val maxOffY = (128f - sizeY / 2f - 2f).coerceAtLeast(0f)
            val clampedX = transform.offsetX.coerceIn(-maxOffX, maxOffX).toDouble()
            val clampedY = transform.offsetY.coerceIn(-maxOffY, maxOffY).toDouble()
            val cx = (bb[0] + bb[3]) / 2.0
            val cy = (bb[1] + bb[4]) / 2.0
            val minZ = bb[2]
            model.translateAll(128.0 - cx + clampedX, 128.0 - cy + clampedY, -minZ)
        }
    }
}

