package com.forge.creator5.slicer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * Invokes the cross-compiled Android NDK CuraEngine binary (libcuraengine.so)
 * in a dedicated subprocess with 4-toolhead Creator 5 definitions.
 */
class CuraEngineRunner(private val context: Context) {

    companion object {
        private val PROGRESS_RE = Regex("""Progress:.*?\s([0-9.]+)%""")
        private val LOG_TIME_RE = Regex("""Print time \(s\):\s*(\d+)""")
        private val LOG_FILAMENT_RE = Regex("""^;Filament used:\s*(.+)$""")
        private val METERS_RE = Regex("""([0-9]+(?:\.[0-9]+)?)m""")
        private val TIME_RE = Regex("""^;TIME:(\d+)""")
        private val FILAMENT_RE = Regex("""^;Filament used:\s*([0-9.]+)m""")
        private val LAYER_COUNT_RE = Regex("""^;LAYER_COUNT:(\d+)""")
        private val EXPLICIT_TOOL_RE = Regex("""\bT([0-3])\b""")
        private val HEX_COLOR_RE = Regex("^[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$")

        val DEFAULT_TOOLHEAD_COLORS = listOf("#FFFFFF", "#38BDF8", "#FF6B35", "#1B1B1B")

        fun normalizeHexColor(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().removePrefix("#")
            if (!HEX_COLOR_RE.matches(clean)) return null
            return "#${clean.substring(0, 6).uppercase()}"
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
         * Canonical starting toolhead shared between CuraEngine CLI (`adhesion_extruder_nr`),
         * `machine_start_gcode` (`T{initial_extruder_nr}`), and default support assignment.
         * Uses the lowest assigned part toolhead so even with adhesion=none it matches CuraEngine.
         */
        fun primaryToolhead(config: SliceConfig): Int =
            config.parts.minOfOrNull { it.toolhead.coerceIn(0, 3) } ?: 0

        /** Parses per-extruder meter values from CuraEngine's `;Filament used: 0.41m, 0m, 1.02m` log line. */
        fun parseLogFilamentMetersByTool(line: String): List<Double>? {
            val payload = LOG_FILAMENT_RE.find(line)?.groupValues?.get(1) ?: return null
            val parsed = METERS_RE.findAll(payload)
                .map { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                .take(4)
                .toList()
            if (parsed.isEmpty() || parsed.sum() <= 0.0) return null
            return List(4) { idx -> parsed.getOrElse(idx) { 0.0 } }
        }

        /** Sums per-extruder meter values from CuraEngine's `;Filament used: 0.41m, 0m, 1.02m` log line. */
        fun parseLogFilamentMeters(line: String): Double? =
            parseLogFilamentMetersByTool(line)?.sum()?.takeIf { it > 0.0 }

        /**
         * Pure helper (unit-testable on JVM) that builds the exact CuraEngine CLI arguments
         * for multi-toolhead Creator 5 slicing.
         */
        fun buildCommand(
            engineBinary: File,
            definitionsDir: File,
            config: SliceConfig,
            outputGcode: File
        ): List<String> {
            require(config.parts.isNotEmpty()) { "At least one mesh part is required to slice." }

            val args = mutableListOf(
                engineBinary.absolutePath,
                "slice",
                "-v",
                "-p",
                "-j", File(definitionsDir, "creator5.def.json").absolutePath
            )

            // IMPORTANT: CuraEngine CLI does NOT evaluate fdmprinter.def.json "value" expressions;
            // every setting falls back to its static default_value. So we must pass the *leaf*
            // settings the engine actually reads (e.g. infill_line_distance, support_top_distance,
            // support_infill_extruder_nr, material_initial_print_temperature), not just parents.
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

            val lineWidth = 0.4
            val infillPct = config.infillPercent.coerceIn(0, 100)
            // Gyroid multiplier = 1 → line_distance = line_width * 100 / density
            val infillLineDistance = if (infillPct == 0) 0.0 else lineWidth * 100.0 / infillPct
            val topLayers = kotlin.math.ceil(1.0 / q.layerHeight - 1e-6).toInt().coerceAtLeast(3)
            val bottomLayers = kotlin.math.ceil(0.8 / q.layerHeight - 1e-6).toInt().coerceAtLeast(3)
            val supportSpeed = (q.printSpeed * 0.6).toInt()
            val supportInterfaceSpeed = (q.printSpeed * 0.4).toInt()
            val primeTowerSpeed = (q.printSpeed * 0.5).toInt()

            args += listOf(
                // Layers & lines
                "-s", "layer_height=${q.layerHeight}",
                "-s", "layer_height_0=0.2",
                "-s", "initial_layer_line_width_factor=110.0",
                "-s", "wall_line_count=${q.wallLineCount}",
                "-s", "top_layers=$topLayers",
                "-s", "bottom_layers=$bottomLayers",
                "-s", "initial_bottom_layers=$bottomLayers",
                // Infill (leaf: infill_line_distance is what the engine uses)
                "-s", "infill_pattern=gyroid",
                "-s", "infill_sparse_density=$infillPct",
                "-s", "infill_line_distance=${"%.4f".format(java.util.Locale.US, infillLineDistance)}",
                "-s", "infill_sparse_thickness=${q.layerHeight}",
                // Speeds (leaves)
                "-s", "speed_print=${q.printSpeed}",
                "-s", "speed_wall=${q.innerWallSpeed}",
                "-s", "speed_wall_0=${q.outerWallSpeed}",
                "-s", "speed_wall_x=${q.innerWallSpeed}",
                "-s", "speed_infill=${q.infillSpeed}",
                "-s", "speed_topbottom=${q.topBottomSpeed}",
                "-s", "speed_roofing=${q.topBottomSpeed}",
                "-s", "speed_support=$supportSpeed",
                "-s", "speed_support_infill=$supportSpeed",
                "-s", "speed_support_interface=$supportInterfaceSpeed",
                "-s", "speed_support_roof=$supportInterfaceSpeed",
                "-s", "speed_support_bottom=$supportInterfaceSpeed",
                "-s", "speed_prime_tower=$primeTowerSpeed",
                "-s", "speed_layer_0=${q.firstLayerSpeed}",
                "-s", "speed_print_layer_0=${q.firstLayerSpeed}",
                "-s", "skirt_brim_speed=${q.firstLayerSpeed}",
                "-s", "speed_travel=${q.travelSpeed}",
                "-s", "speed_travel_layer_0=120",
                // Acceleration control (M204, natively handled by Creator 5 Klipper)
                "-s", "acceleration_enabled=true",
                "-s", "acceleration_print=5000",
                "-s", "acceleration_wall=4000",
                "-s", "acceleration_wall_0=2500",
                "-s", "acceleration_wall_x=5000",
                "-s", "acceleration_infill=7000",
                "-s", "acceleration_topbottom=4000",
                "-s", "acceleration_roofing=3000",
                "-s", "acceleration_travel=10000",
                "-s", "acceleration_layer_0=1500",
                "-s", "acceleration_print_layer_0=1500",
                "-s", "acceleration_travel_layer_0=4000",
                "-s", "acceleration_skirt_brim=1500",
                // Bridge settings (matches OrcaSlicer bridge slowdown + 100% fan)
                "-s", "bridge_settings_enabled=true",
                "-s", "bridge_wall_speed=25",
                "-s", "bridge_wall_material_flow=85",
                "-s", "bridge_skin_speed=25",
                "-s", "bridge_skin_material_flow=85",
                "-s", "bridge_fan_speed=100",
                "-s", "bridge_skin_speed_2=40",
                "-s", "bridge_skin_material_flow_2=100",
                "-s", "bridge_fan_speed_2=100",
                "-s", "bridge_skin_speed_3=60",
                "-s", "bridge_skin_material_flow_3=100",
                "-s", "bridge_fan_speed_3=100",
                // Retraction (leaves)
                "-s", "retraction_enable=true",
                "-s", "retraction_amount=0.8",
                "-s", "retraction_speed=30",
                "-s", "retraction_retract_speed=30",
                "-s", "retraction_prime_speed=30",
                "-s", "retraction_hop_enabled=true",
                "-s", "retraction_hop=0.4",
                "-s", "retraction_hop_after_extruder_switch_height=0.4",
                "-s", "retraction_combing=noskin",
                "-s", "switch_extruder_retraction_amount=1.2",
                "-s", "switch_extruder_retraction_speeds=30",
                "-s", "switch_extruder_retraction_speed=30",
                "-s", "switch_extruder_prime_speed=30",
                // Cooling, overhang slowdown, carve order, seam, bed
                "-s", "cool_fan_speed_0=0",
                "-s", "cool_fan_full_layer=3",
                "-s", "cool_min_layer_time=8",
                "-s", "cool_min_speed=20",
                "-s", "wall_overhang_angle=50",
                "-s", "wall_overhang_speed_factor=35",
                "-s", "carve_multiple_volumes=true",
                "-s", "alternate_carve_order=false",
                "-s", "z_seam_type=sharpest_corner",
                "-s", "material_bed_temperature=$bedTemp",
                "-s", "material_bed_temperature_layer_0=$bedTemp",
                // Adhesion printed by the SAME toolhead that starts the print (default was T0!)
                "-s", "adhesion_type=${config.adhesion.curaValue}",
                "-s", "adhesion_extruder_nr=$primaryTool",
                "-s", "skirt_line_count=2",
                "-s", "brim_line_count=15",
                // Prime tower (back-right corner X=[222..242], Y=[222..242] with brim)
                "-s", "prime_tower_enable=$enablePrimeTower",
                "-s", "prime_tower_size=20",
                "-s", "prime_tower_position_x=242",
                "-s", "prime_tower_position_y=222",
                "-s", "prime_tower_min_volume=6",
                "-s", "prime_tower_brim_enable=true",
                "-s", "center_object=${config.centerOnBed}"
            )

            // Supports — every support extruder leaf must be pinned, otherwise they default to T0
            if (config.supportMode != SupportMode.NONE) {
                val isTree = config.supportStructure == SupportStructure.TREE
                val supportBottomDist = if (config.supportMode == SupportMode.EVERYWHERE) "0.2" else "0"
                val supportInfillRate = if (isTree) "0" else "15"
                val supportLineDist = if (isTree) "0" else "2.6667"
                args += listOf(
                    "-s", "support_enable=true",
                    "-s", "support_type=${config.supportMode.curaValue}",
                    "-s", "support_structure=${config.supportStructure.curaValue}",
                    "-s", "support_extruder_nr=$supportTool",
                    "-s", "support_infill_extruder_nr=$supportTool",
                    "-s", "support_extruder_nr_layer_0=$supportTool",
                    "-s", "support_interface_extruder_nr=$supportTool",
                    "-s", "support_roof_extruder_nr=$supportTool",
                    "-s", "support_bottom_extruder_nr=$supportTool",
                    "-s", "support_z_distance=0.2",
                    "-s", "support_top_distance=0.2",
                    "-s", "support_bottom_distance=$supportBottomDist",
                    "-s", "support_xy_distance=0.6",
                    "-s", "support_infill_rate=$supportInfillRate",
                    "-s", "support_line_distance=$supportLineDist",
                    "-s", "support_interface_enable=true",
                    "-s", "support_roof_enable=true",
                    "-s", "support_bottom_enable=false",
                    "-s", "support_interface_density=60",
                    "-s", "support_roof_density=60",
                    "-s", "support_roof_pattern=lines",
                    "-s", "support_roof_line_distance=0.6667",
                    "-s", "support_interface_height=0.6",
                    "-s", "support_roof_height=0.6"
                )
                if (isTree) {
                    args += listOf(
                        "-s", "support_tree_angle=45",
                        "-s", "support_tree_branch_distance=2",
                        "-s", "support_tree_branch_diameter=2",
                        "-s", "support_tree_branch_diameter_angle=5",
                        "-s", "support_tree_collision_resolution=0.4"
                    )
                }
            } else {
                args += listOf("-s", "support_enable=false")
            }

            // Per-extruder T0..T3 material parameters. Initial/final temps pinned to the print temp:
            // their static defaults (200 / 195 °C) made every color start and end ~20 °C too cold.
            // material_adhesion_tendency controls CuraEngine's PrimeTower extruder_order[0] so
            // unused toolheads (e.g. T0 on a T2+T3 print) are never pulled into the prime tower.
            for (t in 0..3) {
                val mat = config.toolheadMaterials[t] ?: MaterialPreset.PLA
                val adhesionTendency = when {
                    t == primaryTool -> 0
                    t in usedToolheads -> 1
                    else -> 10
                }
                args += listOf(
                    "-e$t",
                    "-s", "material_print_temperature=${mat.nozzleTemp}",
                    "-s", "material_print_temperature_layer_0=${mat.nozzleTemp}",
                    "-s", "material_initial_print_temperature=${mat.nozzleTemp}",
                    "-s", "material_final_print_temperature=${mat.nozzleTemp}",
                    "-s", "material_standby_temperature=${mat.standbyTemp}",
                    "-s", "material_adhesion_tendency=$adhesionTendency",
                    "-s", "cool_fan_speed=${mat.fanSpeed}",
                    "-s", "cool_fan_speed_min=${mat.fanSpeed}",
                    "-s", "cool_fan_speed_max=${mat.fanSpeed}"
                )
            }

            // Per-mesh STL inputs with explicit -e$t immediately before -l so CuraEngine
            // binds each mesh's settings to its own extruder train (not the last -e3 from the loop).
            // Painted inlays get infill_mesh_order=0 so they always carve out of the uncut base mesh (order=1).
            for (part in config.parts) {
                val t = part.toolhead.coerceIn(0, 3)
                val meshOrder = if (part.isPaintedInlay) 0 else 1
                args += listOf(
                    "-e$t",
                    "-l", part.stlFile.absolutePath,
                    "-s", "extruder_nr=$t",
                    "-s", "infill_mesh_order=$meshOrder"
                )
            }

            args += listOf("-o", outputGcode.absolutePath)
            return args
        }

        /**
         * Post-processes CuraEngine CLI output for the FlashForge Creator 5:
         * 1. Prepends Flash Studio / OrcaSlicer-compatible HEADER_BLOCK (with filament colors,
         *    types, and per-extruder usage) and EXECUTABLE_BLOCK markers.
         * 2. Substitutes all Cura-style `{placeholder}` tokens (e.g. `{material_bed_temperature_layer_0}`,
         *    `{material_print_temperature_layer_0}`, `{initial_extruder_nr}`, `{material_print_temperature}`)
         *    that CuraEngine CLI leaves literal (unlike desktop Cura's Python frontend), which otherwise
         *    freeze the Creator 5's Klipper firmware immediately on print start!
         * 3. Appends an OrcaSlicer-compatible `; CONFIG_BLOCK_START` / `; CONFIG_BLOCK_END` footer
         *    with `filament_colour`, `extruder_colour`, `filament_type`, and machine/print metadata
         *    so external G-code viewers render multi-color toolpaths accurately.
         */
        fun postProcessCreator5Gcode(gcodeFile: File, config: SliceConfig, stats: SliceResult) {
            val activeMaterials = config.parts.map { config.toolheadMaterials[it.toolhead] ?: MaterialPreset.PLA }
            val bedTemp = activeMaterials.maxOfOrNull { it.bedTemp } ?: 60
            val initialTool = primaryToolhead(config)
            val initialNozzleTemp = (config.toolheadMaterials[initialTool] ?: MaterialPreset.PLA).nozzleTemp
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
                append("; generated by Forge Mobile Slicer\n")
                append("; total layer number: ${stats.layerCount}\n")
                append("; filament_diameter: 1.75,1.75,1.75,1.75\n")
                append("; filament_colour: $filamentColorsStr\n")
                append("; filament_type: $filamentTypesStr\n")
                if (totalMeters > 0.0) {
                    append("; filament used [mm] = ${mmByTool.joinToString(", ") { "%.2f".format(java.util.Locale.US, it) }}\n")
                    append("; filament used [m] = ${"%.3f".format(java.util.Locale.US, totalMeters)}\n")
                    append("; filament used [cm3] = ${cm3ByTool.joinToString(", ") { "%.2f".format(java.util.Locale.US, it) }}\n")
                    append("; filament used [g] = ${gramsByTool.joinToString(", ") { "%.2f".format(java.util.Locale.US, it) }}\n")
                    append("; total filament used [g] = ${"%.2f".format(java.util.Locale.US, totalGrams)}\n")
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
                append("; filament_density = ${materials.joinToString(",") { "%.2f".format(java.util.Locale.US, it.densityGPerCm3) }}\n")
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
            var currentTool = initialTool
            var skippingAutoPreStart = false
            tmpFile.bufferedWriter(Charsets.UTF_8, 64 * 1024).use { out ->
                out.write(header)
                gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                    for (rawLine in lines) {
                        val trimmed = rawLine.trim()
                        // Strip CuraEngine CLI's dummy header placeholders (;TIME:6666, ;Filament used: 0m, INT_MAX bounds)
                        if (trimmed == ";TIME:6666" ||
                            trimmed == ";Filament used: 0m" ||
                            trimmed.startsWith(";MINX:2.14748") ||
                            trimmed.startsWith(";MINY:2.14748") ||
                            trimmed.startsWith(";MINZ:2.14748") ||
                            trimmed.startsWith(";MAXX:-2.14748") ||
                            trimmed.startsWith(";MAXY:-2.14748") ||
                            trimmed.startsWith(";MAXZ:-2.14748")
                        ) {
                            continue
                        }
                        // Strip CuraEngine's auto-injected pre-start block (which heats unused
                        // standby extruders like M109 T3 S160 and sets M82 before ;start_gcode)
                        if (trimmed.startsWith(";Generated with Cura_SteamEngine")) {
                            skippingAutoPreStart = true
                            continue
                        }
                        if (skippingAutoPreStart) {
                            if (trimmed == ";start_gcode") {
                                skippingAutoPreStart = false
                            } else {
                                continue
                            }
                        }

                        if (trimmed.length >= 2 && trimmed[0] == 'T' && trimmed[1].isDigit()) {
                            trimmed.substring(1).takeWhile { it.isDigit() }.toIntOrNull()?.let { t ->
                                if (t in 0..3) currentTool = t
                            }
                        }

                        val line = if (rawLine.contains('{')) {
                            val explicitTool = EXPLICIT_TOOL_RE.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                            val tempTool = explicitTool ?: currentTool
                            val toolTemp = (config.toolheadMaterials[tempTool] ?: MaterialPreset.PLA).nozzleTemp
                            rawLine
                                .replace("{material_bed_temperature_layer_0}", bedTemp.toString())
                                .replace("{material_bed_temperature}", bedTemp.toString())
                                .replace("{material_print_temperature_layer_0}", initialNozzleTemp.toString())
                                .replace("{material_print_temperature}", toolTemp.toString())
                                .replace("{initial_extruder_nr}", initialTool.toString())
                        } else {
                            rawLine
                        }
                        out.write(line)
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

    fun isEngineBundled(): Boolean = engineBinaryFile().exists()

    private fun engineBinaryFile(): File =
        File(context.applicationInfo.nativeLibraryDir, "libcuraengine.so")

    private fun ensureDefinitionsExtracted(): File {
        val dir = File(context.filesDir, "slicer_defs").apply { mkdirs() }
        val assetFiles = context.assets.list("slicer").orEmpty()
        for (name in assetFiles) {
            val out = File(dir, name)
            context.assets.open("slicer/$name").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
        }
        return dir
    }

    suspend fun slice(
        config: SliceConfig,
        outputGcode: File,
        onProgress: (SliceProgress) -> Unit = {}
    ): Result<SliceResult> = withContext(Dispatchers.IO) {
        runCatching {
            val binary = engineBinaryFile()
            if (!binary.exists()) {
                error("CuraEngine binary (libcuraengine.so) is not bundled yet. Run native/curaengine-android/build_curaengine_android.sh first.")
            }

            val defsDir = ensureDefinitionsExtracted()
            val cmd = buildCommand(binary, defsDir, config, outputGcode)

            onProgress(SliceProgress("Starting CuraEngine...", 0.05f))
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()

            var logTimeSec = 0
            var logFilamentMeters = 0.0
            var logFilamentByTool: List<Double> = emptyList()
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        coroutineContext.ensureActive()
                        val match = PROGRESS_RE.find(line)
                        if (match != null) {
                            val pct = (match.groupValues[1].toFloatOrNull() ?: 0f) / 100f
                            onProgress(SliceProgress("Slicing...", pct.coerceIn(0.05f, 0.95f)))
                        }
                        LOG_TIME_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { sec ->
                            if (sec > 0) logTimeSec = sec
                        }
                        parseLogFilamentMetersByTool(line)?.let { byTool ->
                            logFilamentByTool = byTool
                            logFilamentMeters = byTool.sum()
                        }
                    }
                }

                val exitCode = process.waitFor()
                if (exitCode != 0 || !outputGcode.exists()) {
                    error("CuraEngine exited with code $exitCode")
                }
            } catch (t: Throwable) {
                process.destroyForcibly()
                throw t
            }

            onProgress(SliceProgress("Formatting Creator 5 G-code...", 0.98f))
            val stats = parseGcodeStats(outputGcode, logTimeSec, logFilamentMeters, logFilamentByTool)
            postProcessCreator5Gcode(outputGcode, config, stats)
            onProgress(SliceProgress("Done", 1.0f))
            stats
        }
    }

    private fun parseGcodeStats(
        gcodeFile: File,
        logTimeSec: Int = 0,
        logFilamentMeters: Double = 0.0,
        logFilamentByTool: List<Double> = emptyList()
    ): SliceResult {
        var headerTimeSec = 0
        var headerFilamentMeters = 0.0
        var layers = 0

        gcodeFile.bufferedReader().use { reader ->
            repeat(120) {
                val line = reader.readLine() ?: return@repeat
                TIME_RE.find(line)?.let {
                    val v = it.groupValues[1].toIntOrNull() ?: 0
                    if (v != 6666) headerTimeSec = v
                }
                FILAMENT_RE.find(line)?.let { headerFilamentMeters = it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                LAYER_COUNT_RE.find(line)?.let { layers = it.groupValues[1].toIntOrNull() ?: 0 }
            }
        }

        return SliceResult(
            gcodeFile = gcodeFile,
            estimatedTimeSeconds = if (logTimeSec > 0) logTimeSec else headerTimeSec,
            filamentUsedMeters = if (logFilamentMeters > 0.0) logFilamentMeters else headerFilamentMeters,
            layerCount = layers,
            filamentUsedMetersByTool = logFilamentByTool
        )
    }
}

