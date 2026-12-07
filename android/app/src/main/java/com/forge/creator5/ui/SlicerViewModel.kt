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
import com.forge.creator5.slicer.FilamentColorMatcher
import com.forge.creator5.slicer.ForgeSlicerRunner
import com.forge.creator5.slicer.GcodePreviewData
import com.forge.creator5.slicer.GcodePreviewParser
import com.forge.creator5.slicer.InfillPattern
import com.forge.creator5.slicer.MachineProfile
import com.forge.creator5.slicer.MaterialPreset
import com.forge.creator5.slicer.MeshPart
import com.forge.creator5.slicer.ModelComplexityAnalyzer
import com.forge.creator5.slicer.PartTransform
import com.forge.creator5.slicer.PlateArranger
import com.forge.creator5.slicer.PrintProfile
import com.forge.creator5.slicer.SavedSliceMatch
import com.forge.creator5.slicer.SliceConfig
import com.forge.creator5.slicer.SliceResult
import com.forge.creator5.slicer.SlicedModelStore
import com.forge.creator5.slicer.SlicerProfileStore
import com.forge.creator5.slicer.StlUtils
import com.forge.creator5.slicer.SupportMode
import com.forge.creator5.slicer.SupportStructure
import com.forge.creator5.slicer.ThreeMfImporter
import com.forge.creator5.slicer.VirtualColorMix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
    val showTravelMoves: Boolean = true,
    val activeLayerMoveIndex: Int = Int.MAX_VALUE,
    val isLayerPlaybackRunning: Boolean = false,
    val playbackSpeed: Int = 1,
    val selectedGroupId: String? = null,
    val isArranging: Boolean = false,
    val slicedLibraryVersion: Int = 0,
    val engineReady: Boolean = false,
    val engineInitError: String? = null,
    val errorMessage: String? = null,
    val previewWarning: String? = null
)

class SlicerViewModel(application: Application) : AndroidViewModel(application) {

    private val runner = ForgeSlicerRunner(application)
    private val profileStore = SlicerProfileStore(application)
    val slicedModelStore = SlicedModelStore(application)
    private val workspaceDir = File(application.cacheDir, "forge_slicer_workspace").apply { mkdirs() }

    private val _uiState = MutableStateFlow(SlicerUiState())
    val uiState: StateFlow<SlicerUiState> = _uiState.asStateFlow()

    private data class SourceModelRef(
        val key: String,
        val name: String,
        val path: String?,
        val sizeBytes: Long
    )

    private var sliceJob: Job? = null
    private var playbackJob: Job? = null
    private var source3mfFile: File? = null
    private var source3mfEligibleForNative: Boolean = false
    private var currentSourceModel: SourceModelRef? = null
    private var machineManuallySelected = false
    private var manualToolheadEdits = false
    private var latestPrinterDetail: Creator5Detail? = null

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
            if (changed) playbackJob?.cancel()
            state.copy(
                selectedMachineProfile = machine,
                parts = remappedParts,
                supportToolhead = clampedSupportTool,
                sliceResult = if (changed) null else state.sliceResult,
                gcodePreview = if (changed) null else state.gcodePreview,
                previewWarning = if (changed) null else state.previewWarning,
                viewportMode = if (changed) ViewportMode.MODEL_3D else state.viewportMode,
                isLayerPlaybackRunning = if (changed) false else state.isLayerPlaybackRunning,
                activeLayerMoveIndex = if (changed) Int.MAX_VALUE else state.activeLayerMoveIndex,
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
    fun setViewportMode(mode: ViewportMode) {
        if (mode != ViewportMode.SLICED_LAYERS) {
            playbackJob?.cancel()
            _uiState.update { it.copy(viewportMode = mode, isLayerPlaybackRunning = false) }
        } else {
            _uiState.update { it.copy(viewportMode = mode) }
        }
    }

    fun setMaxVisibleLayer(layer: Int) {
        playbackJob?.cancel()
        _uiState.update {
            it.copy(
                maxVisibleLayer = layer.coerceAtLeast(0),
                activeLayerMoveIndex = Int.MAX_VALUE,
                isLayerPlaybackRunning = false
            )
        }
    }

    fun setShowTravelMoves(show: Boolean) {
        _uiState.update { it.copy(showTravelMoves = show) }
    }

    fun setActiveLayerMoveIndex(moveIndex: Int) {
        playbackJob?.cancel()
        _uiState.update {
            it.copy(
                activeLayerMoveIndex = moveIndex.coerceAtLeast(0),
                isLayerPlaybackRunning = false
            )
        }
    }

    fun cyclePlaybackSpeed() {
        _uiState.update { s ->
            val next = when (s.playbackSpeed) {
                1 -> 2
                2 -> 4
                else -> 1
            }
            s.copy(playbackSpeed = next)
        }
    }

    fun toggleLayerPlayback() {
        val snap = _uiState.value
        if (snap.isLayerPlaybackRunning) {
            playbackJob?.cancel()
            _uiState.update { it.copy(isLayerPlaybackRunning = false) }
            return
        }
        val layers = snap.gcodePreview?.layers.orEmpty()
        if (layers.isEmpty()) return
        val activeLayer = layers.getOrNull(snap.maxVisibleLayer.coerceIn(0, layers.lastIndex)) ?: return
        val totalMoves = activeLayer.moveCount
        if (totalMoves <= 0) return

        val startAt = if (snap.activeLayerMoveIndex >= totalMoves) 0 else snap.activeLayerMoveIndex
        playbackJob?.cancel()
        _uiState.update {
            it.copy(
                activeLayerMoveIndex = startAt,
                isLayerPlaybackRunning = true
            )
        }
        playbackJob = viewModelScope.launch {
            while (true) {
                delay(33L)
                val cur = _uiState.value
                if (!cur.isLayerPlaybackRunning) break
                val step = maxOf(1, (totalMoves * cur.playbackSpeed) / 120)
                val next = cur.activeLayerMoveIndex + step
                if (next >= totalMoves) {
                    _uiState.update {
                        it.copy(
                            activeLayerMoveIndex = totalMoves,
                            isLayerPlaybackRunning = false
                        )
                    }
                    break
                } else {
                    _uiState.update { it.copy(activeLayerMoveIndex = next) }
                }
            }
        }
    }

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
        manualToolheadEdits = true
        _uiState.update { state ->
            val maxToolIdx = (state.selectedMachineProfile.toolheadCount - 1).coerceAtLeast(0)
            state.copy(
                parts = state.parts.map {
                    if (it.id == partId) it.copy(toolhead = toolhead.coerceIn(0, maxToolIdx), virtualMix = null)
                    else it
                },
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun assignVirtualMix(partId: String, mix: VirtualColorMix?) {
        manualToolheadEdits = true
        _uiState.update { state ->
            val maxToolIdx = (state.selectedMachineProfile.toolheadCount - 1).coerceAtLeast(0)
            val normalized = mix?.let {
                val p = it.primaryToolhead.coerceIn(0, maxToolIdx)
                val s = it.secondaryToolhead.coerceIn(0, maxToolIdx)
                if (p == s) null else it.copy(primaryToolhead = p, secondaryToolhead = s)
            }
            state.copy(
                parts = state.parts.map {
                    if (it.id == partId) {
                        it.copy(
                            toolhead = normalized?.primaryToolhead ?: it.toolhead,
                            virtualMix = normalized
                        )
                    } else {
                        it
                    }
                },
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun removePart(partId: String) {
        source3mfEligibleForNative = false
        _uiState.update { state ->
            val remaining = state.parts.filterNot { it.id == partId }
            val nextGroup = state.selectedGroupId?.takeIf { gid -> remaining.any { it.groupId == gid } }
                ?: remaining.firstOrNull()?.groupId
            state.copy(
                parts = remaining,
                selectedGroupId = nextGroup,
                sliceResult = null,
                saveStatusMessage = null
            )
        }
    }

    fun selectGroup(groupId: String) {
        _uiState.update { it.copy(selectedGroupId = groupId) }
    }

    fun clearParts() {
        playbackJob?.cancel()
        source3mfFile = null
        source3mfEligibleForNative = false
        currentSourceModel = null
        manualToolheadEdits = false
        _uiState.update {
            it.copy(
                parts = emptyList(),
                selectedGroupId = null,
                transform = PartTransform(),
                sliceResult = null,
                saveStatusMessage = null,
                gcodePreview = null,
                viewportMode = ViewportMode.MODEL_3D,
                maxVisibleLayer = 0,
                activeLayerMoveIndex = Int.MAX_VALUE,
                isLayerPlaybackRunning = false,
                errorMessage = null,
                previewWarning = null
            )
        }
    }

    /**
     * Duplicates the currently selected object group (all parts sharing its groupId, e.g. a flexy
     * animal's disconnected segments) and auto-arranges all groups on the build plate without
     * altering internal relative part positions within any group.
     */
    fun duplicateSelectedGroup() {
        val snapshot = _uiState.value
        if (snapshot.parts.isEmpty() || snapshot.isImporting || snapshot.isSlicing || snapshot.isArranging) return
        val targetGroupId = snapshot.selectedGroupId
            ?.takeIf { gid -> snapshot.parts.any { it.groupId == gid } }
            ?: snapshot.parts.last().groupId
        val sourceGroupParts = snapshot.parts.filter { it.groupId == targetGroupId }
        if (sourceGroupParts.isEmpty()) return

        source3mfEligibleForNative = false
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isArranging = true,
                    errorMessage = null,
                    sliceResult = null,
                    saveStatusMessage = null,
                    gcodePreview = null,
                    viewportMode = ViewportMode.MODEL_3D
                )
            }

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val ts = System.currentTimeMillis()
                    val dupDir = File(workspaceDir, "dup_$ts").apply { mkdirs() }
                    val newGroupId = UUID.randomUUID().toString()
                    val copyNumber = snapshot.parts.map { it.groupId }.distinct().size + 1

                    val clonedParts = sourceGroupParts.mapIndexed { idx, part ->
                        val outFile = File(dupDir, "copy_${idx}_${part.stlFile.name}")
                        part.stlFile.copyTo(outFile, overwrite = true)
                        val baseName = part.name.replace(Regex("\\s*\\(\\d+\\)$"), "")
                        part.copy(
                            id = UUID.randomUUID().toString(),
                            name = "$baseName ($copyNumber)",
                            stlFile = outFile,
                            groupId = newGroupId
                        )
                    }

                    val combined = snapshot.parts + clonedParts
                    val machine = snapshot.selectedMachineProfile
                    val gapMm = 6f / snapshot.transform.scaleFactor.coerceAtLeast(0.1f)
                    val arrange = PlateArranger.computeGroupArrange(
                        parts = combined,
                        bedWidthMm = machine.bedWidthMm.toFloat(),
                        bedDepthMm = machine.bedDepthMm.toFloat(),
                        gapMm = gapMm
                    )
                    val arrangedParts = applyGroupShifts(combined, arrange.shiftsByGroup, File(dupDir, "arranged"))
                    Triple(arrangedParts, newGroupId, arrange.fitsOnBed)
                }
            }

            result.onSuccess { (arrangedParts, newGroupId, fits) ->
                val machine = _uiState.value.selectedMachineProfile
                _uiState.update {
                    it.copy(
                        isArranging = false,
                        parts = arrangedParts,
                        selectedGroupId = newGroupId,
                        transform = it.transform.copy(offsetX = 0f, offsetY = 0f),
                        errorMessage = if (fits) null else "Duplicated, but layout exceeds ${machine.bedWidthMm.toInt()}×${machine.bedDepthMm.toInt()} mm bed."
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(isArranging = false, errorMessage = err.message ?: "Duplicate failed") }
            }
        }
    }

    /**
     * Auto-arranges all object groups on the build plate while keeping every part inside a group
     * (e.g. disconnected flexy animal segments) in the exact same position relative to each other.
     */
    fun autoArrange() {
        val snapshot = _uiState.value
        if (snapshot.parts.isEmpty() || snapshot.isImporting || snapshot.isSlicing || snapshot.isArranging) return

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isArranging = true,
                    errorMessage = null,
                    sliceResult = null,
                    saveStatusMessage = null,
                    gcodePreview = null,
                    viewportMode = ViewportMode.MODEL_3D
                )
            }

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val machine = snapshot.selectedMachineProfile
                    val gapMm = 6f / snapshot.transform.scaleFactor.coerceAtLeast(0.1f)
                    val arrange = PlateArranger.computeGroupArrange(
                        parts = snapshot.parts,
                        bedWidthMm = machine.bedWidthMm.toFloat(),
                        bedDepthMm = machine.bedDepthMm.toFloat(),
                        gapMm = gapMm
                    )
                    val outDir = File(workspaceDir, "arrange_${System.currentTimeMillis()}")
                    val arrangedParts = applyGroupShifts(snapshot.parts, arrange.shiftsByGroup, outDir)
                    val moved = arrange.shiftsByGroup.values.any {
                        kotlin.math.abs(it.dx) > 0.001f || kotlin.math.abs(it.dy) > 0.001f || kotlin.math.abs(it.dz) > 0.001f
                    }
                    Triple(arrangedParts, moved, arrange.fitsOnBed)
                }
            }

            result.onSuccess { (arrangedParts, moved, fits) ->
                if (moved) {
                    source3mfEligibleForNative = false
                }
                val machine = _uiState.value.selectedMachineProfile
                _uiState.update {
                    it.copy(
                        isArranging = false,
                        parts = arrangedParts,
                        transform = it.transform.copy(offsetX = 0f, offsetY = 0f),
                        errorMessage = if (fits) null else "Models exceed ${machine.bedWidthMm.toInt()}×${machine.bedDepthMm.toInt()} mm bed."
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(isArranging = false, errorMessage = err.message ?: "Auto arrange failed") }
            }
        }
    }

    private fun applyGroupShifts(
        parts: List<MeshPart>,
        shiftsByGroup: Map<String, PlateArranger.GroupShift>,
        outDir: File
    ): List<MeshPart> {
        var dirCreated = false
        return parts.mapIndexed { idx, part ->
            val shift = shiftsByGroup[part.groupId] ?: return@mapIndexed part
            if (kotlin.math.abs(shift.dx) <= 0.001f &&
                kotlin.math.abs(shift.dy) <= 0.001f &&
                kotlin.math.abs(shift.dz) <= 0.001f
            ) {
                return@mapIndexed part
            }
            if (!dirCreated) {
                outDir.mkdirs()
                dirCreated = true
            }
            val shiftedFile = File(outDir, "part_${idx}_${part.stlFile.name}")
            val newBounds = StlUtils.translateStl(
                inFile = part.stlFile,
                outFile = shiftedFile,
                dx = shift.dx,
                dy = shift.dy,
                dz = shift.dz
            )
            part.copy(stlFile = shiftedFile, bounds = newBounds)
        }
    }

    /**
     * Remaps imported parts to the closest loaded filament colors on the connected printer
     * (unless the user already manually reassigned toolheads for the current plate).
     */
    fun syncLoadedToolheads(detail: Creator5Detail?) {
        latestPrinterDetail = detail
        val slots = detail?.matlStationInfo?.slotInfos ?: return
        val toolCount = _uiState.value.selectedMachineProfile.toolheadCount.coerceAtLeast(1)
        val maxToolIdx = toolCount - 1
        val loadedTools = slots.filter { it.hasFilament }.map { (it.slotId - 1).coerceIn(0, maxToolIdx) }.sorted()
        if (loadedTools.isEmpty()) return

        _uiState.update { state ->
            if (state.parts.isEmpty()) return@update state
            val remapped = if (!manualToolheadEdits) {
                FilamentColorMatcher.remapPartsToPrinterSlots(state.parts, slots, toolCount)
            } else {
                state.parts.mapIndexed { idx, part ->
                    if (part.isNegativePart || part.toolhead in loadedTools) part
                    else part.copy(toolhead = loadedTools[idx % loadedTools.size])
                }
            }
            if (remapped == state.parts) state else state.copy(parts = remapped, sliceResult = null, saveStatusMessage = null)
        }
    }

    private fun remapPartsWithConnectedPrinter(parts: List<MeshPart>): List<MeshPart> {
        val slots = latestPrinterDetail?.matlStationInfo?.slotInfos ?: return parts
        val toolCount = _uiState.value.selectedMachineProfile.toolheadCount.coerceAtLeast(1)
        return FilamentColorMatcher.remapPartsToPrinterSlots(parts, slots, toolCount)
    }

    fun importModelUri(uri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        val fileName = queryDisplayName(uri) ?: "model.stl"
        val safeFileName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "model.stl" }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isImporting = true,
                    errorMessage = null,
                    previewWarning = null,
                    sliceResult = null,
                    saveStatusMessage = null
                )
            }
            val plateWasEmpty = _uiState.value.parts.isEmpty()
            var candidate3mf: File? = null
            val imported = withContext(Dispatchers.IO) {
                runCatching {
                    val outFile = File(workspaceDir, "${System.currentTimeMillis()}_$safeFileName")
                    resolver.openInputStream(uri)?.use { input ->
                        outFile.outputStream().use { input.copyTo(it, 64 * 1024) }
                    } ?: error("Unable to open model stream")

                    val gid = UUID.randomUUID().toString()
                    when (detectModelFileType(outFile)) {
                        DetectedFileType.THREE_MF -> {
                            val batchDir = File(workspaceDir, "3mf_${System.currentTimeMillis()}").apply { mkdirs() }
                            candidate3mf = outFile
                            ThreeMfImporter.import3mf(outFile, batchDir).map { it.copy(groupId = gid) }
                        }
                        DetectedFileType.STL -> {
                            val summary = StlUtils.inspect(outFile)
                            if (summary.triangleCount <= 0) {
                                outFile.delete()
                                error("No valid triangles found in $fileName (file may be empty or corrupted).")
                            }
                            val toolCount = _uiState.value.selectedMachineProfile.toolheadCount.coerceAtLeast(1)
                            val nextTool = _uiState.value.parts.size % toolCount
                            listOf(
                                MeshPart(
                                    id = UUID.randomUUID().toString(),
                                    name = fileName.substringBeforeLast('.'),
                                    stlFile = outFile,
                                    triangleCount = summary.triangleCount,
                                    bounds = summary.bounds,
                                    toolhead = nextTool,
                                    groupId = gid
                                )
                            )
                        }
                        DetectedFileType.ZIP -> {
                            val extracted = extractZipParts(outFile)
                            outFile.delete()
                            extracted
                        }
                        DetectedFileType.UNKNOWN -> {
                            outFile.delete()
                            error("Unsupported file ($fileName). Choose a .3mf, .stl, or .zip model file.")
                        }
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
                        currentSourceModel = SourceModelRef(
                            key = "$fileName|${candidate3mf!!.length()}",
                            name = fileName,
                            path = null,
                            sizeBytes = candidate3mf!!.length()
                        )
                    } else {
                        candidate3mf?.delete()
                        source3mfEligibleForNative = false
                        if (plateWasEmpty) {
                            val firstSize = newParts.firstOrNull()?.stlFile?.length() ?: 0L
                            currentSourceModel = SourceModelRef(
                                key = "$fileName|$firstSize",
                                name = fileName,
                                path = null,
                                sizeBytes = firstSize
                            )
                        }
                    }
                    manualToolheadEdits = false
                    val mappedParts = remapPartsWithConnectedPrinter(newParts)
                    _uiState.update {
                        it.copy(
                            isImporting = false,
                            parts = it.parts + mappedParts,
                            selectedGroupId = mappedParts.firstOrNull()?.groupId ?: it.selectedGroupId
                        )
                    }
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
    fun importDownloadedFile(
        file: File,
        replaceExisting: Boolean = true,
        pairedSlice: SavedSliceMatch? = null
    ) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isImporting = true,
                    errorMessage = null,
                    previewWarning = null,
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
                            val groupId = UUID.randomUUID().toString()
                            ThreeMfImporter.import3mf(saved3mf, batchDir).map { it.copy(groupId = groupId) }
                        }
                        DetectedFileType.STL -> {
                            val summary = StlUtils.inspect(file)
                            if (summary.triangleCount <= 0) {
                                error("No valid triangles found in ${file.name} (file may be empty or corrupted).")
                            }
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
                        DetectedFileType.ZIP -> extractZipParts(file)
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
                    if (replaceExisting) {
                        currentSourceModel = SourceModelRef(
                            key = file.absolutePath,
                            name = file.name,
                            path = file.absolutePath,
                            sizeBytes = file.length()
                        )
                    }
                    if (replaceExisting && candidate3mf != null) {
                        source3mfFile = candidate3mf
                        source3mfEligibleForNative = true
                    } else {
                        candidate3mf?.delete()
                        source3mfFile = if (replaceExisting) null else source3mfFile
                        source3mfEligibleForNative = false
                    }
                    manualToolheadEdits = false
                    val mappedParts = remapPartsWithConnectedPrinter(newParts)
                    val validPaired = pairedSlice?.takeIf { replaceExisting && it.gcodeFile.exists() }
                    val (loadedResult, loadedPreview, loadedWarning) = if (validPaired != null) {
                        withContext(Dispatchers.IO) {
                            val analysis = ModelComplexityAnalyzer.analyzeSlicedGcode(
                                validPaired.gcodeFile,
                                validPaired.record.layerCount
                            )
                            val parsed = if (!analysis.skipHeavy3dPreview) {
                                runCatching { GcodePreviewParser.parse(validPaired.gcodeFile) }.getOrNull()
                            } else {
                                null
                            }
                            val res = SliceResult(
                                gcodeFile = validPaired.gcodeFile,
                                estimatedTimeSeconds = validPaired.record.estimatedTimeSeconds,
                                filamentUsedMeters = validPaired.record.filamentUsedMeters,
                                layerCount = validPaired.record.layerCount
                            )
                            Triple(res, parsed, analysis.warningMessage)
                        }
                    } else {
                        Triple(null, null, null)
                    }
                    val topLayer = loadedPreview?.layers?.lastOrNull()?.layerIndex ?: 0
                    _uiState.update { state ->
                        state.copy(
                            isImporting = false,
                            parts = if (replaceExisting) mappedParts else state.parts + mappedParts,
                            selectedGroupId = mappedParts.firstOrNull()?.groupId ?: state.selectedGroupId,
                            sliceResult = loadedResult,
                            gcodePreview = loadedPreview,
                            previewWarning = loadedWarning,
                            sliceStage = if (loadedResult != null) "Loaded saved slice" else state.sliceStage,
                            viewportMode = if (loadedPreview != null && loadedPreview.layers.isNotEmpty()) {
                                ViewportMode.SLICED_LAYERS
                            } else {
                                ViewportMode.MODEL_3D
                            },
                            maxVisibleLayer = topLayer,
                            activeLayerMoveIndex = Int.MAX_VALUE,
                            isLayerPlaybackRunning = false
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
            val modelHex = if (slots.isEmpty()) {
                s.parts
                    .firstOrNull { it.toolhead == idx && !it.sourceColorHex.isNullOrBlank() }
                    ?.sourceColorHex
            } else {
                null
            }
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

        playbackJob?.cancel()
        sliceJob?.cancel()
        sliceJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSlicing = true,
                    sliceStage = "Preparing 3D model...",
                    sliceProgress = 0.02f,
                    sliceResult = null,
                    isLayerPlaybackRunning = false,
                    activeLayerMoveIndex = Int.MAX_VALUE,
                    saveStatusMessage = null,
                    errorMessage = null,
                    previewWarning = null
                )
            }

            // Bake Rotate / Scale / Move X-Y into temporary binary STLs centered on the machine bed
            // whenever slicing from STLs or falling back from a rotated multi-object .3mf.
            val bakedParts = if (native3mf == null || hasRotOrScale) {
                withContext(Dispatchers.IO) {
                    val printableParts = s.parts.filterNot { it.isNegativePart }.ifEmpty { s.parts }
                    val combined = BoundingBox(
                        minX = printableParts.minOf { it.bounds.minX },
                        minY = printableParts.minOf { it.bounds.minY },
                        minZ = printableParts.minOf { it.bounds.minZ },
                        maxX = printableParts.maxOf { it.bounds.maxX },
                        maxY = printableParts.maxOf { it.bounds.maxY },
                        maxZ = printableParts.maxOf { it.bounds.maxZ }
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
                _uiState.update { it.copy(sliceStage = "Analyzing G-code complexity...", sliceProgress = 0.99f) }
                val sourceRef = currentSourceModel
                val usedTools = s.parts
                    .flatMap { it.effectiveToolheads((toolCount - 1).coerceAtLeast(0)) }
                    .distinct()
                    .sorted()
                    .ifEmpty { listOf(0) }
                val usedColors = colors.filterKeys { it in usedTools }
                val (preview, gcodeWarning) = withContext(Dispatchers.IO) {
                    val gcodeAnalysis = sliceRes.gcodeAnalysis
                        ?: ModelComplexityAnalyzer.analyzeSlicedGcode(sliceRes.gcodeFile, sliceRes.layerCount)
                    val parsed = if (!gcodeAnalysis.skipHeavy3dPreview) {
                        runCatching { GcodePreviewParser.parse(sliceRes.gcodeFile) }.getOrNull()
                    } else {
                        null
                    }
                    if (sourceRef != null) {
                        runCatching {
                            slicedModelStore.saveSliceForModel(
                                modelKey = sourceRef.key,
                                modelName = sourceRef.name,
                                modelPath = sourceRef.path,
                                modelSizeBytes = sourceRef.sizeBytes,
                                sourceGcodeFile = sliceRes.gcodeFile,
                                sliceResult = sliceRes,
                                usedToolheads = usedTools,
                                toolColorsHex = usedColors,
                                previewData = parsed
                            )
                        }
                    }
                    parsed to gcodeAnalysis.warningMessage
                }
                val topLayer = preview?.layers?.lastOrNull()?.layerIndex ?: 0
                _uiState.update {
                    it.copy(
                        isSlicing = false,
                        sliceProgress = 1f,
                        sliceStage = "Ready to print or save",
                        sliceResult = sliceRes,
                        gcodePreview = preview,
                        previewWarning = gcodeWarning,
                        slicedLibraryVersion = if (sourceRef != null) it.slicedLibraryVersion + 1 else it.slicedLibraryVersion,
                        viewportMode = if (preview != null && preview.layers.isNotEmpty()) {
                            ViewportMode.SLICED_LAYERS
                        } else {
                            ViewportMode.MODEL_3D
                        },
                        maxVisibleLayer = topLayer,
                        activeLayerMoveIndex = Int.MAX_VALUE,
                        isLayerPlaybackRunning = false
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

    private fun extractZipParts(file: File): List<MeshPart> {
        val extractDir = File(workspaceDir, "zip_${System.currentTimeMillis()}").apply { mkdirs() }
        val extracted = mutableListOf<MeshPart>()
        var idx = 0
        ZipInputStream(file.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val entryName = File(entry.name).name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val entryLower = entryName.lowercase()
                if (!entry.isDirectory && !entryName.startsWith("._")) {
                    if (entryLower.endsWith(".3mf")) {
                        val tmp3mf = File(extractDir, "nested_$idx.3mf")
                        tmp3mf.outputStream().use { zip.copyTo(it) }
                        val subDir = File(extractDir, "m3f_$idx")
                        val gid = UUID.randomUUID().toString()
                        tmp3mf.inputStream().use {
                            extracted += ThreeMfImporter.import3mf(it, subDir).map { p -> p.copy(groupId = gid) }
                        }
                        tmp3mf.delete()
                        idx++
                    } else if (entryLower.endsWith(".stl")) {
                        val outStl = File(extractDir, "${idx}_$entryName")
                        outStl.outputStream().use { zip.copyTo(it) }
                        val summary = StlUtils.inspect(outStl)
                        if (summary.triangleCount > 0) {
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
                        } else {
                            outStl.delete()
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        return extracted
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

        // Fall back to hardened binary/ASCII STL inspection (handles padded binary STLs safely)
        if (StlUtils.inspect(file).triangleCount > 0) {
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

