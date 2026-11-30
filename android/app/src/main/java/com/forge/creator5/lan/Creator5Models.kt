package com.forge.creator5.lan

import kotlinx.serialization.Serializable

data class PrinterCredentials(
    val ip: String,
    val serialNumber: String,
    val checkCode: String,
    val port: Int = 8898
) {
    val baseUrl: String get() = "http://$ip:$port"
}

data class DiscoveredPrinter(
    val ip: String,
    val name: String,
    val serialNumber: String?
)

@Serializable
data class AuthRequest(
    val serialNumber: String,
    val checkCode: String
)

@Serializable
data class DetailResponse(
    val code: Int = -1,
    val message: String = "",
    val detail: Creator5Detail? = null
)

@Serializable
data class Creator5Detail(
    val name: String = "Creator 5",
    val model: String = "Creator 5",
    val firmwareVersion: String = "",
    val ipAddr: String = "",
    val macAddr: String = "",
    val measure: String = "256X256X256",
    val status: String = "unknown",
    val errorCode: String = "",
    val doorStatus: String = "",
    val lightStatus: String = "close",
    val camera: Int = 0,
    val cameraStreamUrl: String = "",
    val platTemp: Double = 0.0,
    val platTargetTemp: Double = 0.0,
    val chamberTemp: Double = 0.0,
    val chamberTargetTemp: Double = 0.0,
    val nozzleCnt: Int = 4,
    val nozzleModel: String = "",
    val nozzleTemps: List<Double> = emptyList(),
    val nozzleTargetTemps: List<Double> = emptyList(),
    val printFileName: String = "",
    val printFileThumbUrl: String = "",
    val printProgress: Double = 0.0,
    val printLayer: Int = 0,
    val targetPrintLayer: Int = 0,
    val printDuration: Double = 0.0,
    val estimatedTime: Double = 0.0,
    val remainingDiskSpace: Double = 0.0,
    val matlStationInfo: MaterialStationInfo? = null
)

@Serializable
data class MaterialStationInfo(
    val currentLoadSlot: Int = 0,
    val currentSlot: Int = 0,
    val slotCnt: Int = 4,
    val slotInfos: List<FilamentSlotInfo> = emptyList(),
    val stateAction: Int = 0,
    val stateStep: Int = 0
)

@Serializable
data class FilamentSlotInfo(
    val slotId: Int = 1,
    val hasFilament: Boolean = false,
    val materialName: String = "",
    val materialColor: String = ""
)

@Serializable
data class ProductResponse(
    val code: Int = -1,
    val message: String = "",
    val product: ProductCapabilities? = null
)

@Serializable
data class ProductCapabilities(
    val chamberTempCtrlState: Int = 0,
    val externalFanCtrlState: Int = 0,
    val internalFanCtrlState: Int = 0,
    val lightCtrlState: Int = 0,
    val nozzleTempCtrlState: Int = 0,
    val platformTempCtrlState: Int = 0
)

@Serializable
data class GcodeListResponse(
    val code: Int = -1,
    val message: String = "",
    val gcodeList: List<String> = emptyList(),
    val gcodeListDetail: List<GcodeFileEntry> = emptyList()
)

@Serializable
data class GcodeFileEntry(
    val gcodeFileName: String = "",
    val gcodeToolCnt: Int = 1,
    val gcodeToolDatas: List<GcodeToolData> = emptyList(),
    val printingTime: Double = 0.0,
    val totalFilamentWeight: Double = 0.0,
    val useMatlStation: Boolean = false
)

@Serializable
data class GcodeToolData(
    val toolId: Int = 0,
    val slotId: Int = 1,
    val materialName: String = "",
    val materialColor: String = "",
    val filamentWeight: Double = 0.0
)

@Serializable
data class BasicApiResponse(
    val code: Int = -1,
    val message: String = ""
)

@Serializable
data class ControlRequest(
    val serialNumber: String,
    val checkCode: String,
    val payload: ControlPayload
)

@Serializable
data class ControlPayload(
    val cmd: String,
    val args: Map<String, String>
)

@Serializable
data class PrintGcodeRequest(
    val serialNumber: String,
    val checkCode: String,
    val fileName: String,
    val levelingBeforePrint: Boolean = false,
    val flowCalibration: Boolean = false,
    val timeLapseVideo: Boolean = false,
    val materialMappings: List<MaterialMappingEntry> = emptyList()
)

/**
 * Matches OrcaSlicer's Flashforge.cpp `materialMappings` header JSON schema (Base64-encoded).
 */
@Serializable
data class MaterialMappingEntry(
    val toolId: Int,
    val slotId: Int,
    val materialName: String,
    val toolMaterialColor: String,
    val slotMaterialColor: String
)

@Serializable
data class TemperatureCtlRequest(
    val serialNumber: String,
    val checkCode: String,
    val payload: TemperatureCtlPayload
)

@Serializable
data class TemperatureCtlPayload(
    val cmd: String = "temperatureCtl_cmd",
    val args: TemperatureCtlArgs
)

@Serializable
data class TemperatureCtlArgs(
    val platform: Int = -200, // -200 = ignore, -100 = off, >0 = target C
    val chamber: Int = -200,
    val nozzles: List<Int> = listOf(-200, -200, -200, -200) // MUST be 4 elements for Creator 5
)

@Serializable
data class PrinterCtlRequest(
    val serialNumber: String,
    val checkCode: String,
    val payload: PrinterCtlPayload
)

@Serializable
data class PrinterCtlPayload(
    val cmd: String = "printerCtl_cmd",
    val args: PrinterCtlArgs
)

@Serializable
data class PrinterCtlArgs(
    val zAxisCompensation: Double = -200.0,
    val speed: Int = -200,
    val chamberFan: Int = -200,
    val coolingFan: Int = -200
)

@Serializable
data class GcodeThumbRequest(
    val serialNumber: String,
    val checkCode: String,
    val fileName: String
)

@Serializable
data class GcodeThumbResponse(
    val code: Int = -1,
    val message: String = "",
    val imageData: String = ""
)

