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
        private val TIME_RE = Regex("""^;TIME:(\d+)""")
        private val FILAMENT_RE = Regex("""^;Filament used:\s*([0-9.]+)m""")
        private val LAYER_COUNT_RE = Regex("""^;LAYER_COUNT:(\d+)""")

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

            // Global print quality & bed settings
            val activeMaterials = config.parts.map { config.toolheadMaterials[it.toolhead] ?: MaterialPreset.PLA }
            val bedTemp = activeMaterials.maxOf { it.bedTemp }

            args += listOf(
                "-s", "layer_height=${config.quality.layerHeight}",
                "-s", "wall_line_count=${config.quality.wallLineCount}",
                "-s", "speed_print=${config.quality.printSpeed}",
                "-s", "infill_sparse_density=${config.infillPercent}",
                "-s", "material_bed_temperature=$bedTemp",
                "-s", "material_bed_temperature_layer_0=$bedTemp",
                "-s", "adhesion_type=${config.adhesion.curaValue}",
                "-s", "prime_tower_enable=false",
                "-s", "center_object=${config.centerOnBed}"
            )

            // Supports (including optional dedicated Creator 5 support toolhead!)
            if (config.supportMode != SupportMode.NONE) {
                args += listOf(
                    "-s", "support_enable=true",
                    "-s", "support_type=${config.supportMode.curaValue}"
                )
                config.supportToolhead?.let { supT ->
                    args += listOf(
                        "-s", "support_extruder_nr=${supT.coerceIn(0, 3)}",
                        "-s", "support_interface_extruder_nr=${supT.coerceIn(0, 3)}"
                    )
                }
            } else {
                args += listOf("-s", "support_enable=false")
            }

            // Per-extruder T0..T3 material parameters
            for (t in 0..3) {
                val mat = config.toolheadMaterials[t] ?: MaterialPreset.PLA
                args += listOf(
                    "-e$t",
                    "-s", "material_print_temperature=${mat.nozzleTemp}",
                    "-s", "material_print_temperature_layer_0=${mat.nozzleTemp}",
                    "-s", "material_standby_temperature=${mat.standbyTemp}",
                    "-s", "cool_fan_speed=${mat.fanSpeed}"
                )
            }

            // Per-mesh STL inputs with assigned Creator 5 toolhead (T0..T3)
            for (part in config.parts) {
                args += listOf(
                    "-l", part.stlFile.absolutePath,
                    "-s", "extruder_nr=${part.toolhead.coerceIn(0, 3)}"
                )
            }

            args += listOf("-o", outputGcode.absolutePath)
            return args
        }

        /**
         * Post-processes CuraEngine CLI output for the FlashForge Creator 5:
         * 1. Prepends Flash Studio Desktop HEADER_BLOCK / EXECUTABLE_BLOCK markers.
         * 2. Substitutes all Cura-style `{placeholder}` tokens (e.g. `{material_bed_temperature_layer_0}`,
         *    `{material_print_temperature_layer_0}`, `{initial_extruder_nr}`, `{material_print_temperature}`)
         *    that CuraEngine CLI leaves literal (unlike desktop Cura's Python frontend), which otherwise
         *    freeze the Creator 5's Klipper firmware immediately on print start!
         */
        fun postProcessCreator5Gcode(gcodeFile: File, config: SliceConfig, stats: SliceResult) {
            val activeMaterials = config.parts.map { config.toolheadMaterials[it.toolhead] ?: MaterialPreset.PLA }
            val bedTemp = activeMaterials.maxOfOrNull { it.bedTemp } ?: 60
            val initialTool = config.parts.firstOrNull()?.toolhead?.coerceIn(0, 3) ?: 0
            val initialNozzleTemp = (config.toolheadMaterials[initialTool] ?: MaterialPreset.PLA).nozzleTemp

            val h = stats.estimatedTimeSeconds / 3600
            val m = (stats.estimatedTimeSeconds % 3600) / 60
            val s = stats.estimatedTimeSeconds % 60
            val header = buildString {
                append("; estimated printing time (normal mode) = 0d ${h}h ${m}m ${s}s\n")
                append("; HEADER_BLOCK_START\n")
                append("; generated by Forge Mobile Slicer\n")
                append("; total layer number: ${stats.layerCount}\n")
                append("; filament_diameter: 1.75,1.75,1.75,1.75\n")
                append("; HEADER_BLOCK_END\n")
                append("; EXECUTABLE_BLOCK_START\n")
            }

            val tmpFile = File(gcodeFile.parentFile, "${gcodeFile.name}.tmp")
            var currentTool = initialTool
            var skippingAutoPreStart = false
            tmpFile.bufferedWriter(Charsets.UTF_8, 64 * 1024).use { out ->
                out.write(header)
                gcodeFile.bufferedReader(Charsets.UTF_8, 64 * 1024).useLines { lines ->
                    for (rawLine in lines) {
                        val trimmed = rawLine.trim()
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
                            val toolTemp = (config.toolheadMaterials[currentTool] ?: MaterialPreset.PLA).nozzleTemp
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

            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        coroutineContext.ensureActive()
                        val match = PROGRESS_RE.find(line)
                        if (match != null) {
                            val pct = (match.groupValues[1].toFloatOrNull() ?: 0f) / 100f
                            onProgress(SliceProgress("Slicing...", pct.coerceIn(0.05f, 0.95f)))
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
            val stats = parseGcodeStats(outputGcode)
            postProcessCreator5Gcode(outputGcode, config, stats)
            onProgress(SliceProgress("Done", 1.0f))
            stats
        }
    }

    private fun parseGcodeStats(gcodeFile: File): SliceResult {
        var timeSec = 0
        var filamentMeters = 0.0
        var layers = 0

        gcodeFile.bufferedReader().use { reader ->
            repeat(80) {
                val line = reader.readLine() ?: return@repeat
                TIME_RE.find(line)?.let { timeSec = it.groupValues[1].toIntOrNull() ?: 0 }
                FILAMENT_RE.find(line)?.let { filamentMeters = it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                LAYER_COUNT_RE.find(line)?.let { layers = it.groupValues[1].toIntOrNull() ?: 0 }
            }
        }

        return SliceResult(
            gcodeFile = gcodeFile,
            estimatedTimeSeconds = timeSec,
            filamentUsedMeters = filamentMeters,
            layerCount = layers
        )
    }
}

