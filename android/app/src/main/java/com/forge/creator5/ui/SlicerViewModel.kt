package com.forge.creator5.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.forge.creator5.lan.Creator5Detail
import com.forge.creator5.slicer.AdhesionMode
import com.forge.creator5.slicer.BoundingBox
import com.forge.creator5.slicer.BuiltInProfiles
import com.forge.creator5.slicer.ForgeSlicerRunner
import com.forge.creator5.slicer.GcodePreviewData
import com.forge.creator5.slicer.GcodePreviewParser
import com.forge.creator5.slicer.InfillPattern
import com.forge.creator5.slicer.MachineProfile
import com.forge.creator5.slicer.MaterialPreset
import com.forge.creator5.slicer.MeshPart
import com.forge.creator5.slicer.PartTransform
import com.forge.creator5.slicer.PrintProfile
import com.forge.creator5.slicer.SliceConfig
import com.forge.creator5.slicer.SliceResult
import com.forge.creator5.slicer.SlicerProfileStore
import com.forge.creator5.slicer.StlUtils
import com.forge.creator5.slicer.SupportMode
import com.forge.creator5.slicer.SupportStructure
import com.forge.creator5.slicer.ThreeMfImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

data class SlicerUiState(
    val parts: List<MeshPart> = emptyList(),
    val transform: PartTransform = PartTransform(),
    val machineProfiles: List<MachineProfile> = BuiltInProfiles.allMachines,
    val selectedMachineProfile: MachineProfile = BuiltInProfiles.CREATOR_5,
    val printProfiles: List<PrintProfile> = BuiltInProfiles.allPrintProfiles,
    val selectedPrintProfileId: String = BuiltInProfiles.STANDARD.id,
    val activePrintProfile: PrintProfile = BuiltInProfiles.STANDARD,
    val isProfileModified: Boolean = false,
    val supportToolhead: Int? = null,
    val isImporting: Boolean = false,
    val isSlicing: Boolean = false,
    val sliceStage: String = "",
    val sliceProgress: Float = 0f,
    val sliceResult: SliceResult? = null,
    val isSavingGcode: Boolean = false,
    val saveStatusMessage: String? = null,
    val gcodePreview: GcodePreviewData? = null,
    val viewportMode: ViewportMode = ViewportMode.MODEL_3D,
    val maxVisibleLayer: Int = 0,
    val engineReady: Boolean = false,
    val engineInitError: String? = null,
    val errorMessage: String? = null
)

class SlicerViewModel(application: Application) : AndroidViewModel(application) {

    private val runner = ForgeSlicerRunner(application)
    private val profileStore = SlicerProfileStore(application)
    private val workspaceDir = File(application.cacheDir, "forge_slicer_workspace").apply { mkdirs() }

    private val _uiState = MutableStateFlow(SlicerUiState())
    val uiState: StateFlow<SlicerUiState> = _uiState.asStateFlow()

    private var sliceJob: Job? = null
    private var source3mfFile: File? = null
    private var source3mfEligibleForNative: Boolean = false
    private var machineManuallySelected = false

    init {
        val allPrint = profileStore.allPrintProfiles()
        val savedPrintId = profileStore.getSelectedPrintProfileId()
        val selectedPrint = allPrint.firstOrNull { it.id == savedPrintId } ?: BuiltInProfiles.STANDARD
        val savedMachine = BuiltInProfiles.machineById(profileStore.getSelectedMachineId())
        _uiState.update {
            it.copy(
                machineProfiles = BuiltInProfiles.allMachines,
                selectedMachineProfile = savedMachine,
                printProfiles = allPrint,
                selectedPrintProfileId = selectedPrint.id,
                activePrintProfile = selectedPrint,
                isProfileModified = false
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            val res = runner.ensureInitialized()
            _uiState.update {
                it.copy(
                    engineReady = res.isSuccess,
                    engineInitError = res.exceptionOrNull()?.message
                )
            }
        }
    }

    private fun updateActivePrintProfile(transform: (PrintProfile) -> PrintProfile) {
        _uiState.update { state ->
            val updated = transform(state.activePrintProfile)
            val baseline = state.printProfiles.firstOrNull { it.id == state.selectedPrintProfileId }
            val modified = baseline == null || !updated.hasSameSettingsAs(baseline)
            state.copy(
                activePrintProfile = updated,
                isProfileModified = modified,
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun selectMachineProfile(machineId: String, userInitiated: Boolean = true) {
        val machine = BuiltInProfiles.machineById(machineId)
        if (userInitiated) {
            machineManuallySelected = true
            profileStore.saveSelectedMachineId(machine.id)
        }
        _uiState.update { state ->
            val changed = state.selectedMachineProfile.id != machine.id
            val maxToolIdx = (machine.toolheadCount - 1).coerceAtLeast(0)
            val remappedParts = state.parts.map { p ->
                val clampedTool = p.toolhead.coerceIn(0, maxToolIdx)
                if (clampedTool == p.toolhead) p else p.copy(toolhead = clampedTool)
            }
            val clampedSupportTool = state.supportToolhead?.coerceIn(0, maxToolIdx)
            state.copy(
                selectedMachineProfile = machine,
                parts = remappedParts,
                supportToolhead = clampedSupportTool,
                sliceResult = if (changed) null else state.sliceResult,
                gcodePreview = if (changed) null else state.gcodePreview,
                viewportMode = if (changed) ViewportMode.MODEL_3D else state.viewportMode,
                saveStatusMessage = if (changed) null else state.saveStatusMessage
            )
        }
    }

    fun syncPrinterProfile(detail: Creator5Detail?) {
        if (detail == null || machineManuallySelected) return
        val chamberFlag = if (detail.chamberTargetTemp > 0 || detail.model.contains("pro", ignoreCase = true)) 1 else 0
        val detected = BuiltInProfiles.detectMachineProfile(detail.model, chamberFlag)
        if (detected.id != _uiState.value.selectedMachineProfile.id) {
            selectMachineProfile(detected.id, userInitiated = false)
        }
    }

    fun selectPrintProfile(profileId: String) {
        _uiState.update { state ->
            val chosen = state.printProfiles.firstOrNull { it.id == profileId } ?: return@update state
            profileStore.saveSelectedPrintProfileId(chosen.id)
            state.copy(
                selectedPrintProfileId = chosen.id,
                activePrintProfile = chosen,
                isProfileModified = false,
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun saveCustomPrintProfile(rawName: String) {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return
        val state = _uiState.value
        val newProfile = state.activePrintProfile.copy(
            id = "custom_${System.currentTimeMillis()}",
            name = trimmed,
            isBuiltIn = false
        )
        val updatedCustom = profileStore.loadCustomPrintProfiles() + newProfile
        profileStore.saveCustomPrintProfiles(updatedCustom)
        profileStore.saveSelectedPrintProfileId(newProfile.id)
        val all = BuiltInProfiles.allPrintProfiles + updatedCustom
        _uiState.update {
            it.copy(
                printProfiles = all,
                selectedPrintProfileId = newProfile.id,
                activePrintProfile = newProfile,
                isProfileModified = false,
                saveStatusMessage = "Saved profile \"$trimmed\""
            )
        }
    }

    fun deleteCustomPrintProfile(profileId: String) {
        val existingCustom = profileStore.loadCustomPrintProfiles()
        val updatedCustom = existingCustom.filterNot { it.id == profileId }
        if (updatedCustom.size == existingCustom.size) return
        profileStore.saveCustomPrintProfiles(updatedCustom)
        val all = BuiltInProfiles.allPrintProfiles + updatedCustom
        _uiState.update { state ->
            val wasSelected = state.selectedPrintProfileId == profileId
            val fallback = if (wasSelected) BuiltInProfiles.STANDARD else state.activePrintProfile
            val nextId = if (wasSelected) fallback.id else state.selectedPrintProfileId
            if (wasSelected) {
                profileStore.saveSelectedPrintProfileId(nextId)
            }
            state.copy(
                printProfiles = all,
                selectedPrintProfileId = nextId,
                activePrintProfile = fallback,
                isProfileModified = if (wasSelected) false else state.isProfileModified
            )
        }
    }

    fun setInfill(pct: Int) = updateActivePrintProfile { it.copy(infillPercent = pct.coerceIn(0, 100)) }
    fun setInfillPattern(pattern: InfillPattern) = updateActivePrintProfile { it.copy(infillPattern = pattern) }
    fun setSupportMode(m: SupportMode) = updateActivePrintProfile { it.copy(supportMode = m) }
    fun setSupportStructure(st: SupportStructure) = updateActivePrintProfile { it.copy(supportStructure = st) }
    fun setSupportToolhead(t: Int?) = _uiState.update { it.copy(supportToolhead = t, sliceResult = null, saveStatusMessage = null) }
    fun setAdhesion(a: AdhesionMode) = updateActivePrintProfile { it.copy(adhesion = a) }
    fun setPrimeTowerEnabled(enabled: Boolean) = updateActivePrintProfile { it.copy(primeTowerEnabled = enabled) }
    fun setViewportMode(mode: ViewportMode) = _uiState.update { it.copy(viewportMode = mode) }
    fun setMaxVisibleLayer(layer: Int) = _uiState.update { it.copy(maxVisibleLayer = layer.coerceAtLeast(0)) }

    fun rotateBy(dx: Float = 0f, dy: Float = 0f, dz: Float = 0f) {
        _uiState.update { s ->
            s.copy(
                transform = s.transform.copy(
                    rotX = (s.transform.rotX + dx) % 360f,
                    rotY = (s.transform.rotY + dy) % 360f,
                    rotZ = (s.transform.rotZ + dz) % 360f
                ),
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun setScalePercent(pct: Float) {
        _uiState.update { s ->
            s.copy(
                transform = s.transform.copy(scalePercent = pct.coerceIn(10f, 300f)),
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun setOffsetX(x: Float) {
        _uiState.update { s ->
            val maxOffset = (s.selectedMachineProfile.bedCenterX - 10f).coerceAtLeast(20f)
            s.copy(
                transform = s.transform.copy(offsetX = x.coerceIn(-maxOffset, maxOffset)),
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun setOffsetY(y: Float) {
        _uiState.update { s ->
            val maxOffset = (s.selectedMachineProfile.bedCenterY - 10f).coerceAtLeast(20f)
            s.copy(
                transform = s.transform.copy(offsetY = y.coerceIn(-maxOffset, maxOffset)),
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun resetTransform() {
        _uiState.update { it.copy(transform = PartTransform(), sliceResult = null, saveStatusMessage = null) }
    }

    fun assignToolhead(partId: String, toolhead: Int) {
        _uiState.update { state ->
            val maxToolIdx = (state.selectedMachineProfile.toolheadCount - 1).coerceAtLeast(0)
            state.copy(
                parts = state.parts.map { if (it.id == partId) it.copy(toolhead = toolhead.coerceIn(0, maxToolIdx)) else it },
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun removePart(partId: String) {
        source3mfEligibleForNative = false
        _uiState.update { state ->
            state.copy(parts = state.parts.filterNot { it.id == partId }, sliceResult = null, saveStatusMessage = null)
        }
    }

    fun clearParts() {
        source3mfFile = null
        source3mfEligibleForNative = false
        _uiState.update {
            it.copy(
                parts = emptyList(),
                transform = PartTransform(),
                sliceResult = null,
                saveStatusMessage = null,
                gcodePreview = null,
                viewportMode = ViewportMode.MODEL_3D,
                maxVisibleLayer = 0,
                errorMessage = null
            )
        }
    }

    /** Ensures all parts are assigned to loaded toolhead slots when the printer reports matlStationInfo. */
    fun syncLoadedToolheads(detail: Creator5Detail?) {
        val slots = detail?.matlStationInfo?.slotInfos ?: return
        val maxToolIdx = (_uiState.value.selectedMachineProfile.toolheadCount - 1).coerceAtLeast(0)
        val loadedTools = slots.filter { it.hasFilament }.map { (it.slotId - 1).coerceIn(0, maxToolIdx) }.sorted()
        if (loadedTools.isEmpty()) return

        _uiState.update { state ->
            val remapped = state.parts.mapIndexed { idx, part ->
                if (part.toolhead in loadedTools) part
                else part.copy(toolhead = loadedTools[idx % loadedTools.size])
            }
            if (remapped == state.parts) state else state.copy(parts = remapped, sliceResult = null, saveStatusMessage = null)
        }
    }

    fun importModelUri(uri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        val fileName = queryDisplayName(uri) ?: "model.stl"

        viewModelScope.launch {
            _uiState.update { it.copy(isImporting = true, errorMessage = null, sliceResult = null, saveStatusMessage = null) }
            val plateWasEmpty = _uiState.value.parts.isEmpty()
            var candidate3mf: File? = null
            val imported = withContext(Dispatchers.IO) {
                runCatching {
                    val lower = fileName.lowercase()
                    if (lower.endsWith(".3mf")) {
                        val batchDir = File(workspaceDir, "3mf_${System.currentTimeMillis()}").apply { mkdirs() }
                        val saved3mf = File(workspaceDir, "source_${System.currentTimeMillis()}.3mf")
                        resolver.openInputStream(uri)?.use { stream ->
                            saved3mf.outputStream().use { stream.copyTo(it, 64 * 1024) }
                        } ?: error("Unable to open .3mf stream")
                        candidate3mf = saved3mf
                        ThreeMfImporter.import3mf(saved3mf, batchDir)
                    } else {
                        val outFile = File(workspaceDir, "${System.currentTimeMillis()}_$fileName")
                        resolver.openInputStream(uri)?.use { input ->
                            outFile.outputStream().use { input.copyTo(it) }
                        } ?: error("Unable to open .stl stream")
                        val summary = StlUtils.inspect(outFile)
                        val toolCount = _uiState.value.selectedMachineProfile.toolheadCount.coerceAtLeast(1)
                        val nextTool = _uiState.value.parts.size % toolCount
                        listOf(
                            MeshPart(
                                id = UUID.randomUUID().toString(),
                                name = fileName.substringBeforeLast('.'),
                                stlFile = outFile,
                                triangleCount = summary.triangleCount,
                                bounds = summary.bounds,
                                toolhead = nextTool
                            )
                        )
                    }
                }
            }

            imported.onSuccess { newParts ->
                if (newParts.isEmpty()) {
                    candidate3mf?.delete()
                    _uiState.update { it.copy(isImporting = false, errorMessage = "No 3D meshes found in $fileName") }
                } else {
                    if (plateWasEmpty && candidate3mf != null) {
                        source3mfFile = candidate3mf
                        source3mfEligibleForNative = true
                    } else {
                        candidate3mf?.delete()
                        source3mfEligibleForNative = false
                    }
                    _uiState.update { it.copy(isImporting = false, parts = it.parts + newParts) }
                }
            }.onFailure { err ->
                candidate3mf?.delete()
                _uiState.update { it.copy(isImporting = false, errorMessage = err.message ?: "Import failed") }
            }
        }
    }

    /**
     * Imports a downloaded .stl, .3mf, or .zip (containing .stl/.3mf files) from the built-in
     * MakerWorld / Printables browser straight onto the Creator 5 build plate.
     */
    fun importDownloadedFile(file: File, replaceExisting: Boolean = true) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isImporting = true,
                    errorMessage = null,
                    sliceResult = null,
                    saveStatusMessage = null,
                    gcodePreview = null,
                    viewportMode = ViewportMode.MODEL_3D
                )
            }

            var candidate3mf: File? = null
            val imported = withContext(Dispatchers.IO) {
                runCatching {
                    val detectedType = detectModelFileType(file)
                    when (detectedType) {
                        DetectedFileType.THREE_MF -> {
                            val batchDir = File(workspaceDir, "3mf_${System.currentTimeMillis()}").apply { mkdirs() }
                            val saved3mf = File(workspaceDir, "source_${System.currentTimeMillis()}.3mf")
                            file.copyTo(saved3mf, overwrite = true)
                            candidate3mf = saved3mf
                            ThreeMfImporter.import3mf(saved3mf, batchDir)
                        }
                        DetectedFileType.STL -> {
                            val summary = StlUtils.inspect(file)
                            listOf(
                                MeshPart(
                                    id = UUID.randomUUID().toString(),
                                    name = file.nameWithoutExtension,
                                    stlFile = file,
                                    triangleCount = summary.triangleCount,
                                    bounds = summary.bounds,
                                    toolhead = 0
                                )
                            )
                        }
                        DetectedFileType.ZIP -> {
                            val extractDir = File(workspaceDir, "zip_${System.currentTimeMillis()}").apply { mkdirs() }
                            val extracted = mutableListOf<MeshPart>()
                            var idx = 0
                            ZipInputStream(file.inputStream()).use { zip ->
                                while (true) {
                                    val entry = zip.nextEntry ?: break
                                    val entryName = File(entry.name).name
                                    val entryLower = entryName.lowercase()
                                    if (!entry.isDirectory && !entryName.startsWith("._")) {
                                        if (entryLower.endsWith(".3mf")) {
                                            val tmp3mf = File(extractDir, "nested_$idx.3mf")
                                            tmp3mf.outputStream().use { zip.copyTo(it) }
                                            val subDir = File(extractDir, "m3f_$idx")
                                            tmp3mf.inputStream().use {
                                                extracted += ThreeMfImporter.import3mf(it, subDir)
                                            }
                                            tmp3mf.delete()
                                            idx++
                                        } else if (entryLower.endsWith(".stl")) {
                                            val outStl = File(extractDir, "${idx}_$entryName")
                                            outStl.outputStream().use { zip.copyTo(it) }
                                            val summary = StlUtils.inspect(outStl)
                                            val toolCount = _uiState.value.selectedMachineProfile.toolheadCount.coerceAtLeast(1)
                                            extracted += MeshPart(
                                                id = UUID.randomUUID().toString(),
                                                name = entryName.substringBeforeLast('.'),
                                                stlFile = outStl,
                                                triangleCount = summary.triangleCount,
                                                bounds = summary.bounds,
                                                toolhead = idx % toolCount
                                            )
                                            idx++
                                        }
                                    }
                                    zip.closeEntry()
                                }
                            }
                            extracted
                        }
                        DetectedFileType.UNKNOWN -> {
                            error("Unsupported file (${file.name}). Download a .3mf, .stl, or .zip model file.")
                        }
                    }
                }
            }

            imported.onSuccess { newParts ->
                if (newParts.isEmpty()) {
                    candidate3mf?.delete()
                    _uiState.update {
                        it.copy(isImporting = false, errorMessage = "No .stl or .3mf meshes found inside ${file.name}")
                    }
                } else {
                    if (replaceExisting && candidate3mf != null) {
                        source3mfFile = candidate3mf
                        source3mfEligibleForNative = true
                    } else {
                        candidate3mf?.delete()
                        source3mfFile = if (replaceExisting) null else source3mfFile
                        source3mfEligibleForNative = false
                    }
                    _uiState.update { state ->
                        state.copy(
                            isImporting = false,
                            parts = if (replaceExisting) newParts else state.parts + newParts
                        )
                    }
                }
            }.onFailure { err ->
                candidate3mf?.delete()
                _uiState.update { it.copy(isImporting = false, errorMessage = err.message ?: "Import failed") }
            }
        }
    }

    fun startSlice(printerDetail: Creator5Detail?) {
        val s = _uiState.value
        if (s.parts.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "Import at least one .stl or .3mf file first.") }
            return
        }

        val machine = s.selectedMachineProfile
        val toolCount = machine.toolheadCount.coerceAtLeast(1)

        // Map loaded filaments from matlStationInfo (Slot 1..N -> T0..T(N-1))
        val slots = printerDetail?.matlStationInfo?.slotInfos.orEmpty()
        val materials = (0 until toolCount).associateWith { idx ->
            val slot = slots.firstOrNull { it.slotId == idx + 1 }
            MaterialPreset.fromName(slot?.materialName)
        }
        val colors = (0 until toolCount).associateWith { idx ->
            val printerHex = slots
                .firstOrNull { it.slotId == idx + 1 && it.hasFilament }
                ?.materialColor
                ?.ifBlank { null }
            val modelHex = s.parts
                .firstOrNull { it.toolhead == idx && !it.sourceColorHex.isNullOrBlank() }
                ?.sourceColorHex
            ForgeSlicerRunner.normalizeHexColor(printerHex)
                ?: ForgeSlicerRunner.normalizeHexColor(modelHex)
                ?: ForgeSlicerRunner.DEFAULT_TOOLHEAD_COLORS[idx % ForgeSlicerRunner.DEFAULT_TOOLHEAD_COLORS.size]
        }

        val config = SliceConfig(
            parts = s.parts,
            machineProfile = machine,
            printProfile = s.activePrintProfile,
            toolheadMaterials = materials,
            toolheadColors = colors,
            supportToolhead = s.supportToolhead
        )

        val baseName = s.parts.firstOrNull()?.name
            ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
            ?.take(32)
            ?.ifBlank { "forge_c5" } ?: "forge_c5"
        val outFile = File(workspaceDir, "${baseName}_${System.currentTimeMillis() % 10000}.gcode")
        val native3mf = source3mfFile?.takeIf { source3mfEligibleForNative && it.exists() }
        val hasRotOrScale = s.transform.rotX != 0f || s.transform.rotY != 0f ||
            s.transform.rotZ != 0f || s.transform.scalePercent != 100f

        sliceJob?.cancel()
        sliceJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSlicing = true,
                    sliceStage = "Preparing 3D model...",
                    sliceProgress = 0.02f,
                    sliceResult = null,
                    saveStatusMessage = null,
                    errorMessage = null
                )
            }

            // Bake Rotate / Scale / Move X-Y into temporary binary STLs centered on the machine bed
            // whenever slicing from STLs or falling back from a rotated multi-object .3mf.
            val bakedParts = if (native3mf == null || hasRotOrScale) {
                withContext(Dispatchers.IO) {
                    val combined = BoundingBox(
                        minX = s.parts.minOf { it.bounds.minX },
                        minY = s.parts.minOf { it.bounds.minY },
                        minZ = s.parts.minOf { it.bounds.minZ },
                        maxX = s.parts.maxOf { it.bounds.maxX },
                        maxY = s.parts.maxOf { it.bounds.maxY },
                        maxZ = s.parts.maxOf { it.bounds.maxZ }
                    )
                    val pivotX = (combined.minX + combined.maxX) / 2f
                    val pivotY = (combined.minY + combined.maxY) / 2f
                    val pivotZ = (combined.minZ + combined.maxZ) / 2f
                    val rotBounds = StlUtils.computeRotatedBounds(combined, s.transform)
                    val halfW = machine.bedCenterX
                    val halfD = machine.bedCenterY
                    // Clamp X/Y offset so the sliced model stays safely inside the machine bed
                    val maxOffX = (halfW - rotBounds.sizeX / 2f - 2f).coerceAtLeast(0f)
                    val maxOffY = (halfD - rotBounds.sizeY / 2f - 2f).coerceAtLeast(0f)
                    val clampedTransform = s.transform.copy(
                        offsetX = s.transform.offsetX.coerceIn(-maxOffX, maxOffX),
                        offsetY = s.transform.offsetY.coerceIn(-maxOffY, maxOffY)
                    )
                    val bakeDir = File(workspaceDir, "baked_${System.currentTimeMillis()}").apply { mkdirs() }

                    s.parts.mapIndexed { idx, part ->
                        val bakedFile = File(bakeDir, "part_$idx.stl")
                        // libslic3r uses literal 0..bedWidth / 0..bedDepth coordinates.
                        val newBounds = StlUtils.writeTransformedBinaryStl(
                            inFile = part.stlFile,
                            outFile = bakedFile,
                            pivotX = pivotX,
                            pivotY = pivotY,
                            pivotZ = pivotZ,
                            transform = clampedTransform,
                            dropMinZ = rotBounds.minZ,
                            bedCenterX = halfW,
                            bedCenterY = halfD
                        )
                        part.copy(stlFile = bakedFile, bounds = newBounds)
                    }
                }
            } else {
                s.parts
            }

            val bakedConfig = config.copy(
                parts = bakedParts,
                centerOnBed = false
            )

            val result = runner.slice(
                config = bakedConfig,
                outputGcode = outFile,
                source3mfFile = native3mf,
                transform = s.transform
            ) { prog ->
                _uiState.update { it.copy(sliceStage = prog.stage, sliceProgress = prog.fraction) }
            }

            result.onSuccess { sliceRes ->
                _uiState.update { it.copy(sliceStage = "Building 3D layer preview...", sliceProgress = 0.99f) }
                val preview = withContext(Dispatchers.IO) {
                    runCatching { GcodePreviewParser.parse(sliceRes.gcodeFile) }.getOrNull()
                }
                val topLayer = preview?.layers?.lastOrNull()?.layerIndex ?: 0
                _uiState.update {
                    it.copy(
                        isSlicing = false,
                        sliceProgress = 1f,
                        sliceStage = "Ready to print or save",
                        sliceResult = sliceRes,
                        gcodePreview = preview,
                        viewportMode = if (preview != null && preview.layers.isNotEmpty()) {
                            ViewportMode.SLICED_LAYERS
                        } else {
                            ViewportMode.MODEL_3D
                        },
                        maxVisibleLayer = topLayer
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isSlicing = false,
                        errorMessage = err.message ?: "Slicing failed"
                    )
                }
            }
        }
    }

    fun cancelSlice() {
        sliceJob?.cancel()
        _uiState.update { it.copy(isSlicing = false, sliceStage = "Cancelled") }
    }

    fun saveGcodeToUri(sourceFile: File, destUri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        viewModelScope.launch {
            _uiState.update { it.copy(isSavingGcode = true, saveStatusMessage = null, errorMessage = null) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    require(sourceFile.exists()) { "Sliced G-code file is no longer available. Please slice again." }
                    val outputStream = runCatching { resolver.openOutputStream(destUri, "wt") }.getOrNull()
                        ?: resolver.openOutputStream(destUri)
                        ?: error("Unable to open destination file for writing")
                    outputStream.use { out ->
                        sourceFile.inputStream().use { input ->
                            input.copyTo(out, bufferSize = 64 * 1024)
                        }
                    }
                    queryDisplayName(destUri) ?: sourceFile.name
                }
            }

            result.onSuccess { savedName ->
                _uiState.update {
                    it.copy(
                        isSavingGcode = false,
                        saveStatusMessage = "Saved $savedName to phone"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isSavingGcode = false,
                        errorMessage = err.message ?: "Failed to save G-code"
                    )
                }
            }
        }
    }

    private enum class DetectedFileType { THREE_MF, STL, ZIP, UNKNOWN }

    /**
     * Detects .3mf, .stl, or .zip even when a server saves the file as .bin
     * (e.g., application/octet-stream without a recognized MIME extension).
     */
    private fun detectModelFileType(file: File): DetectedFileType {
        val lower = file.name.lowercase()
        if (lower.endsWith(".3mf")) return DetectedFileType.THREE_MF
        if (lower.endsWith(".stl")) return DetectedFileType.STL
        if (lower.endsWith(".zip")) return DetectedFileType.ZIP

        val header = ByteArray(84)
        val read = file.inputStream().use { it.read(header) }
        if (read < 4) return DetectedFileType.UNKNOWN

        // Check ZIP / 3MF magic bytes: PK\x03\x04
        if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() && header[3] == 0x04.toByte()
        ) {
            var hasModelXml = false
            runCatching {
                java.util.zip.ZipFile(file).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (e.name.lowercase().endsWith(".model")) {
                            hasModelXml = true
                            break
                        }
                    }
                }
            }
            return if (hasModelXml) DetectedFileType.THREE_MF else DetectedFileType.ZIP
        }

        // Check binary STL exact size match (84 + triCount * 50)
        if (read >= 84) {
            val triCount = java.nio.ByteBuffer.wrap(header, 80, 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .int
            if (triCount > 0 && 84L + triCount.toLong() * 50L == file.length()) {
                return DetectedFileType.STL
            }
        }

        // Check ASCII STL header ("solid ")
        val headText = String(header, 0, minOf(read, 16), Charsets.US_ASCII).trimStart()
        if (headText.startsWith("solid", ignoreCase = true)) {
            return DetectedFileType.STL
        }

        return DetectedFileType.UNKNOWN
    }

    private fun queryDisplayName(uri: Uri): String? {
        val resolver = getApplication<Application>().contentResolver
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return uri.lastPathSegment
    }
}

