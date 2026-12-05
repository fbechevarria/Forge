package com.forge.creator5.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.forge.creator5.lan.Creator5Detail
import com.forge.creator5.lan.DiscoveredPrinter
import com.forge.creator5.lan.FlashForgeDiscovery
import com.forge.creator5.lan.FlashForgeLanClient
import com.forge.creator5.lan.GcodeFileEntry
import com.forge.creator5.lan.MaterialMappingEntry
import com.forge.creator5.lan.PrinterCredentials
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class DashboardUiState(
    val ip: String = "",
    val serialNumber: String = "",
    val checkCode: String = "",
    val isDiscovering: Boolean = false,
    val discoveredPrinters: List<DiscoveredPrinter> = emptyList(),
    val isConnected: Boolean = false,
    val isConnecting: Boolean = false,
    val detail: Creator5Detail? = null,
    val gcodeFiles: List<GcodeFileEntry> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val thumbnails: Map<String, Bitmap> = emptyMap(),
    val isUploading: Boolean = false,
    val uploadProgress: Float = 0f,
    val uploadFileName: String? = null,
    val printNow: Boolean = false,
    val levelingBeforePrint: Boolean = false,
    val statusBanner: String? = null,
    val errorMessage: String? = null
)

class PrinterViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("forge_prefs", Context.MODE_PRIVATE)
    private val client = FlashForgeLanClient()

    private val _uiState = MutableStateFlow(
        DashboardUiState(
            ip = prefs.getString("ip", "") ?: "",
            serialNumber = prefs.getString("serial", "") ?: "",
            checkCode = prefs.getString("code", "") ?: ""
        )
    )
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    private var pollingJob: Job? = null

    init {
        val s = _uiState.value
        if (s.ip.isNotBlank() && s.serialNumber.isNotBlank() && s.checkCode.isNotBlank()) {
            connect()
        }
    }

    fun updateIp(value: String) = _uiState.update { it.copy(ip = value.trim()) }
    fun updateSerial(value: String) = _uiState.update { it.copy(serialNumber = value.trim()) }
    fun updateCheckCode(value: String) = _uiState.update { it.copy(checkCode = value.trim()) }
    fun setPrintNow(value: Boolean) = _uiState.update { it.copy(printNow = value) }
    fun setLeveling(value: Boolean) = _uiState.update { it.copy(levelingBeforePrint = value) }
    fun clearMessages() = _uiState.update { it.copy(errorMessage = null, statusBanner = null) }

    fun discoverPrinters() {
        viewModelScope.launch {
            _uiState.update { it.copy(isDiscovering = true, errorMessage = null, statusBanner = null) }
            val results = FlashForgeDiscovery.discover()
            _uiState.update { state ->
                val first = results.firstOrNull()
                state.copy(
                    isDiscovering = false,
                    discoveredPrinters = results,
                    ip = first?.ip ?: state.ip,
                    serialNumber = first?.serialNumber ?: state.serialNumber,
                    statusBanner = if (results.isEmpty()) {
                        "No Creator 5 found on LAN. Verify Wi-Fi & LAN-Only Mode."
                    } else {
                        "Found ${results.size} printer(s) on LAN."
                    }
                )
            }
        }
    }

    fun selectDiscovered(printer: DiscoveredPrinter) {
        _uiState.update {
            it.copy(
                ip = printer.ip,
                serialNumber = printer.serialNumber ?: it.serialNumber
            )
        }
    }

    fun connect() {
        val creds = currentCreds() ?: run {
            _uiState.update { it.copy(errorMessage = "Enter IP, Serial Number, and CheckCode.") }
            return
        }

        prefs.edit()
            .putString("ip", creds.ip)
            .putString("serial", creds.serialNumber)
            .putString("code", creds.checkCode)
            .apply()

        pollingJob?.cancel()
        pollingJob = viewModelScope.launch {
            _uiState.update { it.copy(isConnecting = true, errorMessage = null) }
            var activeCreds = creds
            var firstResult = client.getDetail(activeCreds)

            // If saved IP stopped responding (e.g. router DHCP changed IP), auto-rediscover by serialNumber
            if (firstResult.isFailure) {
                val relocated = tryRediscoverBySerial(activeCreds)
                if (relocated != null) {
                    activeCreds = relocated
                    firstResult = client.getDetail(activeCreds)
                }
            }

            if (firstResult.isFailure) {
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        isConnected = false,
                        errorMessage = firstResult.exceptionOrNull()?.message ?: "Connection failed"
                    )
                }
                return@launch
            }

            _uiState.update {
                it.copy(
                    isConnecting = false,
                    isConnected = true,
                    detail = firstResult.getOrNull(),
                    statusBanner = "Connected to ${firstResult.getOrNull()?.name ?: "Creator 5"} (${activeCreds.ip})"
                )
            }

            // Lazy-load On-Printer Files on click instead of hitting :8898 on startup.
            var consecutiveFailures = 0
            var autoClearedCurrentCompletion = false
            while (isActive) {
                delay(3000L)
                // Never hammer :8898/detail while a file upload is in progress
                if (_uiState.value.isUploading) continue
                val poll = client.getDetail(activeCreds)
                if (poll.isSuccess) {
                    consecutiveFailures = 0
                    val detail = poll.getOrNull()
                    _uiState.update { it.copy(detail = detail, isConnected = true) }

                    // Auto-clear platform when Creator 5 reports "completed" so next print isn't blocked as busy
                    val st = detail?.status?.lowercase()
                    if (st == "completed") {
                        if (!autoClearedCurrentCompletion) {
                            autoClearedCurrentCompletion = true
                            client.clearPlatform(activeCreds).onSuccess {
                                _uiState.update {
                                    it.copy(
                                        statusBanner = "Print completed — platform auto-cleared & ready!",
                                        errorMessage = null
                                    )
                                }
                            }
                        }
                    } else if (st != null && st != "unknown") {
                        autoClearedCurrentCompletion = false
                    }
                } else {
                    consecutiveFailures++
                    if (consecutiveFailures >= 2) {
                        val relocated = tryRediscoverBySerial(activeCreds)
                        if (relocated != null) {
                            activeCreds = relocated
                            consecutiveFailures = 0
                            _uiState.update {
                                it.copy(
                                    ip = relocated.ip,
                                    isConnected = true,
                                    errorMessage = null,
                                    statusBanner = "Printer IP changed — reconnected at ${relocated.ip}"
                                )
                            }
                        } else if (consecutiveFailures == 2) {
                            _uiState.update {
                                it.copy(
                                    isConnected = false,
                                    errorMessage = "Connection lost to ${activeCreds.ip}. Searching LAN..."
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun tryRediscoverBySerial(creds: PrinterCredentials): PrinterCredentials? {
        val found = FlashForgeDiscovery.discover(timeoutMs = 2000L)
        val match = found.firstOrNull {
            it.serialNumber.equals(creds.serialNumber, ignoreCase = true)
        } ?: found.singleOrNull() ?: return null

        if (match.ip == creds.ip) return null
        val updated = creds.copy(ip = match.ip)
        prefs.edit().putString("ip", updated.ip).apply()
        _uiState.update { it.copy(ip = updated.ip) }
        return updated
    }

    fun setCameraLight(on: Boolean) {
        val creds = currentCreds() ?: return
        viewModelScope.launch {
            client.setLight(creds, on).onSuccess {
                _uiState.update { state ->
                    state.copy(
                        detail = state.detail?.copy(lightStatus = if (on) "open" else "close"),
                        errorMessage = null
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun sendJobAction(action: String) {
        val creds = currentCreds() ?: return
        viewModelScope.launch {
            client.controlJob(creds, action).onSuccess {
                _uiState.update {
                    it.copy(
                        statusBanner = "Sent '$action' command to Creator 5",
                        errorMessage = null
                    )
                }
                delay(1200L)
                refreshNow()
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun clearPlatform() {
        val creds = currentCreds() ?: return
        viewModelScope.launch {
            client.clearPlatform(creds).onSuccess {
                _uiState.update {
                    it.copy(
                        statusBanner = "Platform cleared — Creator 5 is ready!",
                        errorMessage = null
                    )
                }
                delay(1200L)
                refreshNow()
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun preheat(bedTemp: Int, nozzleTemp: Int, label: String) {
        val creds = currentCreds() ?: return
        // Heat the first loaded toolhead slot (or T0 by default); leave others unchanged (-200)
        val firstLoadedIdx = _uiState.value.detail?.matlStationInfo?.slotInfos
            ?.firstOrNull { it.hasFilament }
            ?.let { (it.slotId - 1).coerceIn(0, 3) } ?: 0
        val nozzles = MutableList(4) { -200 }.apply { this[firstLoadedIdx] = nozzleTemp }

        viewModelScope.launch {
            client.setTemperatures(creds, platform = bedTemp, nozzles = nozzles).onSuccess {
                _uiState.update {
                    it.copy(
                        statusBanner = "Preheating $label (Bed ${bedTemp}°C, T$firstLoadedIdx ${nozzleTemp}°C)",
                        errorMessage = null
                    )
                }
                refreshNow()
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun cooldownAll() {
        val creds = currentCreds() ?: return
        viewModelScope.launch {
            client.setTemperatures(creds, platform = -100, nozzles = listOf(0, 0, 0, 0)).onSuccess {
                _uiState.update {
                    it.copy(
                        statusBanner = "Cooling down bed & all 4 toolheads",
                        errorMessage = null
                    )
                }
                refreshNow()
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun setPrintSpeed(speedPercent: Int) {
        val creds = currentCreds() ?: return
        viewModelScope.launch {
            client.setPrintSpeed(creds, speedPercent).onSuccess {
                _uiState.update {
                    it.copy(
                        statusBanner = "Print speed set to $speedPercent%",
                        errorMessage = null
                    )
                }
                refreshNow()
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun printStoredFile(fileName: String) {
        val creds = currentCreds() ?: return
        val state = _uiState.value
        val entry = state.gcodeFiles.firstOrNull { it.gcodeFileName == fileName }
        val slots = state.detail?.matlStationInfo?.slotInfos.orEmpty()
        val is3mf = fileName.lowercase().endsWith(".3mf")
        val useMatl = is3mf && (entry?.useMatlStation == true) && !entry?.gcodeToolDatas.isNullOrEmpty()
        val mappings = if (useMatl) {
            entry!!.gcodeToolDatas.map { td ->
                val slot = slots.firstOrNull { it.slotId == td.slotId }
                val slotColor = slot?.materialColor?.ifBlank { null } ?: td.materialColor.ifBlank { "#FFFFFF" }
                MaterialMappingEntry(
                    toolId = td.toolId,
                    slotId = td.slotId,
                    materialName = td.materialName.ifBlank { slot?.materialName ?: "PLA" },
                    toolMaterialColor = td.materialColor.ifBlank { slotColor },
                    slotMaterialColor = slotColor
                )
            }
        } else {
            emptyList()
        }

        viewModelScope.launch {
            client.printStoredFile(
                creds = creds,
                fileName = fileName,
                levelingBeforePrint = state.levelingBeforePrint,
                useMatlStation = useMatl,
                gcodeToolCnt = maxOf(1, entry?.gcodeToolCnt ?: 1),
                materialMappings = mappings
            ).onSuccess {
                _uiState.update {
                    it.copy(
                        statusBanner = "Started printing $fileName!",
                        errorMessage = null
                    )
                }
                refreshNow()
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun refreshNow() {
        val creds = currentCreds() ?: return
        viewModelScope.launch {
            client.getDetail(creds).onSuccess { detail ->
                _uiState.update { it.copy(detail = detail, errorMessage = null) }
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    /** Populates On-Printer Files & thumbnails lazily when the user expands the files section. */
    fun loadPrinterFiles() {
        val creds = currentCreds() ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingFiles = true) }
            refreshGcodeList(creds)
            _uiState.update { it.copy(isLoadingFiles = false) }
        }
    }

    private suspend fun refreshGcodeList(creds: PrinterCredentials) {
        client.getGcodeList(creds).onSuccess { files ->
            _uiState.update { it.copy(gcodeFiles = files) }
            // Fetch missing thumbnails sequentially so we don't overload :8898
            val existing = _uiState.value.thumbnails
            for (entry in files.take(15)) {
                val name = entry.gcodeFileName
                if (name in existing || _uiState.value.isUploading) continue
                client.getGcodeThumbBytes(creds, name).onSuccess { bytes ->
                    if (bytes != null) {
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp != null) {
                            _uiState.update { s -> s.copy(thumbnails = s.thumbnails + (name to bmp)) }
                        }
                    }
                }
            }
        }
    }

    fun uploadFileUri(
        uri: Uri,
        materialMappings: List<MaterialMappingEntry> = emptyList(),
        gcodeToolCnt: Int = maxOf(1, materialMappings.size),
        printNowOverride: Boolean? = null
    ) {
        val creds = currentCreds() ?: run {
            _uiState.update { it.copy(errorMessage = "Connect to your Creator 5 first.") }
            return
        }

        val resolver = getApplication<Application>().contentResolver
        val (fileName, fileSize) = queryFileMeta(uri) ?: run {
            _uiState.update { it.copy(errorMessage = "Could not read selected file.") }
            return
        }

        val shouldPrintNow = printNowOverride ?: _uiState.value.printNow

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isUploading = true,
                    uploadProgress = 0f,
                    uploadFileName = fileName,
                    errorMessage = null,
                    statusBanner = null
                )
            }

            val state = _uiState.value
            // Per Creator 5 spec (endpoints_creator5_1.9.2.yaml):
            // Always upload with printNow=false (no mappings), then call /printGcode to start cleanly.
            val uploadResult = client.uploadGcode(
                creds = creds,
                fileName = fileName,
                fileSize = fileSize,
                openStream = {
                    if (uri.scheme == "file") {
                        java.io.FileInputStream(java.io.File(uri.path!!))
                    } else {
                        resolver.openInputStream(uri) ?: error("Unable to open file stream")
                    }
                },
                printNow = false,
                levelingBeforePrint = state.levelingBeforePrint,
                materialMappings = emptyList(),
                gcodeToolCnt = gcodeToolCnt,
                onProgress = { pct ->
                    _uiState.update { it.copy(uploadProgress = pct) }
                }
            )

            uploadResult.onSuccess {
                val safeName = FlashForgeLanClient.sanitizeFlashforgeFilename(fileName)
                if (shouldPrintNow) {
                    _uiState.update {
                        it.copy(
                            uploadProgress = 1f,
                            statusBanner = "Uploaded $safeName — starting print..."
                        )
                    }
                    delay(1000L)
                    val startResult = client.printStoredFile(
                        creds = creds,
                        fileName = safeName,
                        levelingBeforePrint = state.levelingBeforePrint,
                        materialMappings = if (safeName.lowercase().endsWith(".3mf")) materialMappings else emptyList()
                    )
                    startResult.onSuccess {
                        _uiState.update {
                            it.copy(
                                isUploading = false,
                                statusBanner = "Printing $safeName on Creator 5!",
                                errorMessage = null
                            )
                        }
                    }.onFailure { err ->
                        _uiState.update {
                            it.copy(
                                isUploading = false,
                                statusBanner = "Uploaded $safeName (saved on printer)",
                                errorMessage = "Uploaded OK, but start failed: ${err.message}"
                            )
                        }
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isUploading = false,
                            uploadProgress = 1f,
                            statusBanner = "Uploaded $safeName to Creator 5!"
                        )
                    }
                }
                delay(1500L)
                refreshNow()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isUploading = false,
                        errorMessage = err.message ?: "Upload failed"
                    )
                }
            }
        }
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long>? {
        if (uri.scheme == "file") {
            val file = uri.path?.let { java.io.File(it) } ?: return null
            return if (file.exists()) file.name to file.length() else null
        }
        val resolver = getApplication<Application>().contentResolver
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else "upload.gcode"
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else -1L
                    return name to size
                }
            }
        return null
    }

    private fun currentCreds(): PrinterCredentials? {
        val s = _uiState.value
        if (s.ip.isBlank() || s.serialNumber.isBlank() || s.checkCode.isBlank()) return null
        return PrinterCredentials(s.ip, s.serialNumber, s.checkCode)
    }
}

