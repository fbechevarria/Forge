package com.forge.creator5.slicer

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

@Serializable
enum class MultiMaterialMode {
    SINGLE_EXTRUDER,
    MULTI_TOOLHEAD,
    SINGLE_EXTRUDER_MMU
}

@Serializable
enum class GcodePostProcessMode {
    FLASHFORGE_ORCA,
    PRUSA_STANDARD
}

@Serializable
enum class InfillPattern(val displayName: String, val prusaValue: String) {
    GYROID("Gyroid", "gyroid"),
    GRID("Grid", "grid"),
    RECTILINEAR("Rectilinear", "rectilinear"),
    LIGHTNING("Lightning", "lightning")
}

@Serializable
data class MachineProfile(
    val id: String,
    val displayName: String,
    val modelName: String,
    val bedWidthMm: Double = 256.0,
    val bedDepthMm: Double = 256.0,
    val bedHeightMm: Double = 256.0,
    val toolheadCount: Int = 4,
    val multiMaterialMode: MultiMaterialMode = MultiMaterialMode.MULTI_TOOLHEAD,
    val nozzleDiameterMm: Double = 0.4,
    val gcodeFlavor: String = "klipper",
    val useRelativeE: Boolean = true,
    val supportsActiveChamber: Boolean = false,
    val maxChamberTemp: Int = 0,
    val supportsFilterFan: Boolean = false,
    val maxNozzleTemp: Int = 300,
    val maxBedTemp: Int = 110,
    val retractLengthMm: Double = 0.8,
    val retractLiftMm: Double = 0.4,
    val retractSpeedMmS: Int = 30,
    val retractLengthToolchangeMm: Double = 3.0,
    val maxFeedrateX: Int = 600,
    val maxFeedrateY: Int = 600,
    val maxFeedrateZ: Int = 20,
    val maxFeedrateE: Int = 30,
    val maxAccelX: Int = 30000,
    val maxAccelY: Int = 30000,
    val maxAccelZ: Int = 300,
    val maxAccelE: Int = 5000,
    val defaultAccel: Int = 10000,
    val perimeterAccel: Int = 10000,
    val externalPerimeterAccel: Int = 5000,
    val infillAccel: Int = 10000,
    val solidInfillAccel: Int = 7000,
    val topSolidInfillAccel: Int = 2000,
    val firstLayerAccel: Int = 500,
    val travelAccel: Int = 10000,
    val maxJerkX: Int = 9,
    val maxJerkY: Int = 9,
    val maxJerkZ: Int = 3,
    val maxJerkE: Double = 2.5,
    val wipeTowerX: Double = 180.0,
    val wipeTowerY: Double = 220.0,
    val wipeTowerWidthMm: Double = 18.0,
    val wipeTowerBrimWidthMm: Double = 2.0,
    val pressureAdvance: Double = 0.025,
    val postProcessMode: GcodePostProcessMode = GcodePostProcessMode.FLASHFORGE_ORCA,
    val isBuiltIn: Boolean = true
) {
    val bedCenterX: Float get() = (bedWidthMm / 2.0).toFloat()
    val bedCenterY: Float get() = (bedDepthMm / 2.0).toFloat()

    val bedShapeString: String
        get() {
            val w = formatDim(bedWidthMm)
            val d = formatDim(bedDepthMm)
            return "0x0,${w}x0,${w}x${d},0x${d}"
        }

    fun buildStartGcode(chamberTemp: Int, filterFanPwm: Int): String {
        if (postProcessMode == GcodePostProcessMode.PRUSA_STANDARD) {
            return buildList {
                add("G90 ; use absolute coordinates")
                add(if (useRelativeE) "M83 ; extruder relative mode" else "M82 ; extruder absolute mode")
                add("M140 S[first_layer_bed_temperature] ; set bed temp")
                add("M104 T[initial_extruder] S{first_layer_temperature[initial_extruder]} ; set initial nozzle temp")
                add("G28 ; home all axes")
                add("M190 S[first_layer_bed_temperature] ; wait for bed temp")
                if (toolheadCount > 1) {
                    add("T[initial_extruder] ; select initial toolhead")
                }
                add("M109 T[initial_extruder] S{first_layer_temperature[initial_extruder]} ; wait for nozzle temp")
            }.joinToString("\n")
        }

        val clampedChamber = if (supportsActiveChamber) chamberTemp.coerceIn(0, maxChamberTemp) else 0
        val clampedFilter = if (supportsFilterFan) filterFanPwm.coerceIn(0, 255) else 0
        val purgeStartX = bedWidthMm.toInt().coerceAtLeast(50)
        val purgeEndX = (purgeStartX - 40).coerceAtLeast(10)

        return buildList {
            add(";start_gcode")
            add("M140 S[first_layer_bed_temperature]")
            add("M106 P101 S0 ; L+R_PLA_Turbo_Fan_0-255")
            add("M106 P2 S0 ; Center_Fresh_Air_Input_Fan")
            if (clampedChamber > 0) {
                add("M141 S$clampedChamber ; Active chamber target")
                add("M191 S$clampedChamber ; Wait for chamber temp")
            } else {
                add("M191 S0 ; Chamber temp")
            }
            add("M106 S0 ; Model_Fan")
            add("M106 P3 S$clampedFilter ; Filter_Unit_Fan")
            add("M104 T[initial_extruder] S{first_layer_temperature[initial_extruder]}")
            add("M190 S[first_layer_bed_temperature]")
            add("G90")
            add(if (useRelativeE) "M83" else "M82")
            add("G1 Z5 F2400")
            add("T[initial_extruder]")
            add("M109 T[initial_extruder] S{first_layer_temperature[initial_extruder]}")
            add("G1 X$purgeStartX Y0 Z0.2 F6000")
            add("G1 E5 F300")
            add("G1 X$purgeEndX E10 F300")
            add(";start_gcode end")
            add("G90")
            add("G21")
            add(if (useRelativeE) "M83" else "M82")
            if (pressureAdvance > 0.0) {
                add("SET_PRESSURE_ADVANCE ADVANCE=${formatDim(pressureAdvance)}")
            }
        }.joinToString("\n")
    }

    fun buildToolchangeGcode(): String {
        if (toolheadCount <= 1) return ""
        if (postProcessMode == GcodePostProcessMode.PRUSA_STANDARD) return "T[next_extruder]"
        return buildList {
            add("{if previous_extruder != -1 && previous_extruder != next_extruder}M104 T[previous_extruder] S{idle_temperature[previous_extruder]}{endif}")
            add("M104 T[next_extruder] S{if layer_num == 0}{first_layer_temperature[next_extruder]}{else}{temperature[next_extruder]}{endif}")
            add("T[next_extruder]")
            add("M109 T[next_extruder] S{if layer_num == 0}{first_layer_temperature[next_extruder]}{else}{temperature[next_extruder]}{endif}")
            if (pressureAdvance > 0.0) {
                add("SET_PRESSURE_ADVANCE ADVANCE=${formatDim(pressureAdvance)}")
            }
        }.joinToString("\n")
    }

    fun buildEndGcode(): String {
        if (postProcessMode == GcodePostProcessMode.PRUSA_STANDARD) {
            return buildList {
                add("G91")
                add("G1 E-1.2 F1800")
                add("G1 Z5 F600")
                add("G90")
                add("M140 S0")
                for (t in 0 until toolheadCount.coerceAtLeast(1)) {
                    add("M104 T$t S0")
                }
                if (supportsActiveChamber) {
                    add("M141 S0")
                }
                add("M107")
                add("M84")
            }.joinToString("\n")
        }

        val parkX = (bedWidthMm * 0.58).toInt().coerceIn(20, bedWidthMm.toInt())
        val parkY = (bedDepthMm * 0.58).toInt().coerceIn(20, bedDepthMm.toInt())
        return buildList {
            add(";end_gcode")
            add("M83")
            add("G1 X$parkX Y$parkY E-1.2 F12000")
            for (t in 0 until toolheadCount.coerceAtLeast(1)) {
                add("M104 T$t S0")
            }
            add("M140 S0")
            if (supportsActiveChamber) {
                add("M141 S0")
            }
            add("M106 S0")
            add("M106 P2 S0")
            if (supportsFilterFan) {
                add("M106 P3 S0")
            }
            add("M106 P101 S0")
        }.joinToString("\n")
    }

    companion object {
        private fun formatDim(v: Double): String {
            val r = round(v)
            return if (abs(v - r) < 1e-6) {
                r.toLong().toString()
            } else {
                String.format(Locale.US, "%.4f", v).trimEnd('0').trimEnd('.')
            }
        }
    }
}

@Serializable
data class PrintProfile(
    val id: String,
    val name: String,
    val layerHeight: Double = 0.20,
    val firstLayerHeight: Double = 0.25,
    val wallLineCount: Int = 2,
    val infillPercent: Int = 15,
    val infillPattern: InfillPattern = InfillPattern.GYROID,
    val printSpeed: Int = 270,
    val outerWallSpeed: Int = 200,
    val innerWallSpeed: Int = 300,
    val infillSpeed: Int = 270,
    val solidInfillSpeed: Int = 250,
    val topBottomSpeed: Int = 200,
    val firstLayerSpeed: Int = 50,
    val travelSpeed: Int = 500,
    val supportMode: SupportMode = SupportMode.NONE,
    val supportStructure: SupportStructure = SupportStructure.NORMAL,
    val adhesion: AdhesionMode = AdhesionMode.NONE,
    val primeTowerEnabled: Boolean = true,
    val isBuiltIn: Boolean = false
) {
    fun hasSameSettingsAs(other: PrintProfile): Boolean =
        layerHeight == other.layerHeight &&
            firstLayerHeight == other.firstLayerHeight &&
            wallLineCount == other.wallLineCount &&
            infillPercent == other.infillPercent &&
            infillPattern == other.infillPattern &&
            printSpeed == other.printSpeed &&
            outerWallSpeed == other.outerWallSpeed &&
            innerWallSpeed == other.innerWallSpeed &&
            infillSpeed == other.infillSpeed &&
            solidInfillSpeed == other.solidInfillSpeed &&
            topBottomSpeed == other.topBottomSpeed &&
            firstLayerSpeed == other.firstLayerSpeed &&
            travelSpeed == other.travelSpeed &&
            supportMode == other.supportMode &&
            supportStructure == other.supportStructure &&
            adhesion == other.adhesion &&
            primeTowerEnabled == other.primeTowerEnabled
}

object BuiltInProfiles {
    val CREATOR_5 = MachineProfile(
        id = "creator5",
        displayName = "Creator 5",
        modelName = "Flashforge Creator 5",
        bedWidthMm = 256.0,
        bedDepthMm = 256.0,
        bedHeightMm = 256.0,
        toolheadCount = 4,
        multiMaterialMode = MultiMaterialMode.MULTI_TOOLHEAD,
        nozzleDiameterMm = 0.4,
        gcodeFlavor = "klipper",
        useRelativeE = true,
        supportsActiveChamber = false,
        maxChamberTemp = 0,
        supportsFilterFan = false,
        maxNozzleTemp = 300,
        maxBedTemp = 110,
        maxAccelX = 30000,
        maxAccelY = 30000,
        wipeTowerX = 205.0,
        wipeTowerY = 205.0,
        isBuiltIn = true
    )

    val CREATOR_5_PRO = MachineProfile(
        id = "creator5_pro",
        displayName = "Creator 5 Pro",
        modelName = "Flashforge Creator 5 Pro",
        bedWidthMm = 256.0,
        bedDepthMm = 256.0,
        bedHeightMm = 256.0,
        toolheadCount = 4,
        multiMaterialMode = MultiMaterialMode.MULTI_TOOLHEAD,
        nozzleDiameterMm = 0.4,
        gcodeFlavor = "klipper",
        useRelativeE = true,
        supportsActiveChamber = true,
        maxChamberTemp = 65,
        supportsFilterFan = true,
        maxNozzleTemp = 320,
        maxBedTemp = 120,
        maxAccelX = 30000,
        maxAccelY = 30000,
        wipeTowerX = 205.0,
        wipeTowerY = 205.0,
        isBuiltIn = true
    )

    val allMachines: List<MachineProfile> = listOf(CREATOR_5, CREATOR_5_PRO)

    fun machineById(id: String?): MachineProfile =
        allMachines.firstOrNull { it.id == id } ?: CREATOR_5

    fun detectMachineProfile(model: String?, chamberCtrlState: Int = 0): MachineProfile {
        val m = model?.lowercase().orEmpty()
        return if (m.contains("pro") || chamberCtrlState > 0) CREATOR_5_PRO else CREATOR_5
    }

    val DRAFT = PrintProfile(
        id = "builtin_draft",
        name = "Draft 0.28",
        layerHeight = 0.28,
        firstLayerHeight = 0.25,
        wallLineCount = 2,
        infillPercent = 15,
        infillPattern = InfillPattern.GYROID,
        printSpeed = 300,
        outerWallSpeed = 220,
        innerWallSpeed = 300,
        infillSpeed = 300,
        solidInfillSpeed = 270,
        topBottomSpeed = 220,
        firstLayerSpeed = 50,
        travelSpeed = 500,
        adhesion = AdhesionMode.NONE,
        isBuiltIn = true
    )

    val STANDARD = PrintProfile(
        id = "builtin_standard",
        name = "Standard 0.20",
        layerHeight = 0.20,
        firstLayerHeight = 0.25,
        wallLineCount = 2,
        infillPercent = 15,
        infillPattern = InfillPattern.GYROID,
        printSpeed = 270,
        outerWallSpeed = 200,
        innerWallSpeed = 300,
        infillSpeed = 270,
        solidInfillSpeed = 250,
        topBottomSpeed = 200,
        firstLayerSpeed = 50,
        travelSpeed = 500,
        adhesion = AdhesionMode.NONE,
        isBuiltIn = true
    )

    val FINE = PrintProfile(
        id = "builtin_fine",
        name = "Fine 0.12",
        layerHeight = 0.12,
        firstLayerHeight = 0.25,
        wallLineCount = 3,
        infillPercent = 20,
        infillPattern = InfillPattern.GYROID,
        printSpeed = 220,
        outerWallSpeed = 140,
        innerWallSpeed = 220,
        infillSpeed = 220,
        solidInfillSpeed = 180,
        topBottomSpeed = 140,
        firstLayerSpeed = 50,
        travelSpeed = 500,
        adhesion = AdhesionMode.NONE,
        isBuiltIn = true
    )

    val STRONG = PrintProfile(
        id = "builtin_strong",
        name = "Strong 0.20",
        layerHeight = 0.20,
        firstLayerHeight = 0.25,
        wallLineCount = 4,
        infillPercent = 40,
        infillPattern = InfillPattern.GYROID,
        printSpeed = 240,
        outerWallSpeed = 160,
        innerWallSpeed = 240,
        infillSpeed = 240,
        solidInfillSpeed = 200,
        topBottomSpeed = 160,
        firstLayerSpeed = 50,
        travelSpeed = 500,
        adhesion = AdhesionMode.NONE,
        isBuiltIn = true
    )

    val allPrintProfiles: List<PrintProfile> = listOf(DRAFT, STANDARD, FINE, STRONG)
}

class SlicerProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("forge_slicer_profiles", Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun getSelectedMachineId(): String =
        prefs.getString(KEY_MACHINE_ID, BuiltInProfiles.CREATOR_5.id) ?: BuiltInProfiles.CREATOR_5.id

    fun saveSelectedMachineId(id: String) {
        prefs.edit().putString(KEY_MACHINE_ID, id).apply()
    }

    fun getSelectedPrintProfileId(): String =
        prefs.getString(KEY_PRINT_PROFILE_ID, BuiltInProfiles.STANDARD.id) ?: BuiltInProfiles.STANDARD.id

    fun saveSelectedPrintProfileId(id: String) {
        prefs.edit().putString(KEY_PRINT_PROFILE_ID, id).apply()
    }

    fun loadCustomPrintProfiles(): List<PrintProfile> {
        val raw = prefs.getString(KEY_CUSTOM_PROFILES, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            json.decodeFromString<List<PrintProfile>>(raw).map { it.copy(isBuiltIn = false) }
        }.getOrDefault(emptyList())
    }

    fun saveCustomPrintProfiles(profiles: List<PrintProfile>) {
        val clean = profiles.filterNot { it.isBuiltIn }
        prefs.edit().putString(KEY_CUSTOM_PROFILES, json.encodeToString(clean)).apply()
    }

    fun allPrintProfiles(): List<PrintProfile> =
        BuiltInProfiles.allPrintProfiles + loadCustomPrintProfiles()

    companion object {
        private const val KEY_MACHINE_ID = "selected_machine_id"
        private const val KEY_PRINT_PROFILE_ID = "selected_print_profile_id"
        private const val KEY_CUSTOM_PROFILES = "custom_print_profiles"
    }
}

