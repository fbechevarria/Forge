package com.forge.creator5

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Print
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.forge.creator5.lan.MaterialMappingEntry
import com.forge.creator5.ui.ForgeTheme
import com.forge.creator5.ui.ModelsScreen
import com.forge.creator5.ui.PrinterDashboardScreen
import com.forge.creator5.ui.PrinterViewModel
import com.forge.creator5.ui.SlicerScreen
import com.forge.creator5.ui.SlicerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private val printerViewModel: PrinterViewModel by viewModels()
    private val slicerViewModel: SlicerViewModel by viewModels()

    private val pickGcodeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            printerViewModel.uploadFileUri(uri)
        }
    }

    private var pendingGcodeFileToSave: File? = null

    private val saveGcodeLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val source = pendingGcodeFileToSave ?: slicerViewModel.uiState.value.sliceResult?.gcodeFile
        pendingGcodeFileToSave = null
        if (uri != null && source != null) {
            slicerViewModel.saveGcodeToUri(source, uri)
        }
    }

    private var pendingSwitchToSlicer by mutableStateOf(false)

    private val pickModelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            importUriToSlicer(uri, switchToSlicer = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        setContent {
            ForgeTheme {
                val pagerState = rememberPagerState(pageCount = { 3 })
                val scope = rememberCoroutineScope()
                val selectedTab = pagerState.currentPage
                var showMakerWorld by rememberSaveable { mutableStateOf(false) }
                val printerState by printerViewModel.uiState.collectAsState()
                val slicerState by slicerViewModel.uiState.collectAsState()

                LaunchedEffect(pendingSwitchToSlicer) {
                    if (pendingSwitchToSlicer) {
                        pendingSwitchToSlicer = false
                        pagerState.animateScrollToPage(2)
                    }
                }

                // Keep Slicer machine profile and part toolheads synced to the connected printer
                LaunchedEffect(printerState.detail, slicerState.parts.size) {
                    slicerViewModel.syncPrinterProfile(printerState.detail)
                    slicerViewModel.syncLoadedToolheads(printerState.detail)
                }

                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { scope.launch { pagerState.animateScrollToPage(0) } },
                                icon = { Icon(Icons.Default.Print, contentDescription = "Printer") },
                                label = { Text("Printer") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = {
                                    if (selectedTab == 1 && showMakerWorld) {
                                        showMakerWorld = false
                                    } else {
                                        scope.launch { pagerState.animateScrollToPage(1) }
                                    }
                                },
                                icon = { Icon(Icons.Default.Folder, contentDescription = "Models") },
                                label = { Text("Models") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { scope.launch { pagerState.animateScrollToPage(2) } },
                                icon = { Icon(Icons.Default.Layers, contentDescription = "Slicer") },
                                label = { Text("Slicer") }
                            )
                        }
                    }
                ) { innerPadding ->
                    HorizontalPager(
                        state = pagerState,
                        userScrollEnabled = !(selectedTab == 1 && showMakerWorld),
                        beyondViewportPageCount = 1,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) { page ->
                        when (page) {
                            1 -> ModelsScreen(
                                slicedModelStore = slicerViewModel.slicedModelStore,
                                libraryVersion = slicerState.slicedLibraryVersion,
                                printerDetail = printerState.detail,
                                showMakerWorld = showMakerWorld,
                                onShowMakerWorldChange = { showMakerWorld = it },
                                onOpenInSlicer = { modelFile, pairedSlice ->
                                    slicerViewModel.importDownloadedFile(modelFile, pairedSlice = pairedSlice)
                                    scope.launch { pagerState.animateScrollToPage(2) }
                                },
                                onPrintPairedGcode = { gcodeFile, mappings, toolCnt ->
                                    scope.launch { pagerState.animateScrollToPage(0) }
                                    printerViewModel.uploadFileUri(
                                        uri = Uri.fromFile(gcodeFile),
                                        materialMappings = mappings,
                                        gcodeToolCnt = toolCnt,
                                        printNowOverride = true
                                    )
                                }
                            )

                            0 -> PrinterDashboardScreen(
                                state = printerState,
                                onIpChange = printerViewModel::updateIp,
                                onSerialChange = printerViewModel::updateSerial,
                                onCheckCodeChange = printerViewModel::updateCheckCode,
                                onDiscover = printerViewModel::discoverPrinters,
                                onConnect = printerViewModel::connect,
                                onRefresh = printerViewModel::refreshNow,
                                onCameraLightChange = printerViewModel::setCameraLight,
                                onJobAction = printerViewModel::sendJobAction,
                                onClearPlatform = printerViewModel::clearPlatform,
                                onPreheat = printerViewModel::preheat,
                                onCooldown = printerViewModel::cooldownAll,
                                onSetSpeed = printerViewModel::setPrintSpeed,
                                onLoadPrinterFiles = printerViewModel::loadPrinterFiles,
                                onPrintStoredFile = printerViewModel::printStoredFile
                            )

                            2 -> SlicerScreen(
                                    state = slicerState,
                                    printerDetail = printerState.detail,
                                    onImportModel = { pickModelLauncher.launch(arrayOf("*/*")) },
                                    onClearAll = slicerViewModel::clearParts,
                                    onDuplicateGroup = slicerViewModel::duplicateSelectedGroup,
                                    onAutoArrange = slicerViewModel::autoArrange,
                                    onSelectGroup = slicerViewModel::selectGroup,
                                    onAssignToolhead = slicerViewModel::assignToolhead,
                                    onAssignVirtualMix = slicerViewModel::assignVirtualMix,
                                    onRemovePart = slicerViewModel::removePart,
                                    onSelectMachineProfile = { id -> slicerViewModel.selectMachineProfile(id) },
                                    onSelectPrintProfile = slicerViewModel::selectPrintProfile,
                                    onSaveCustomProfile = slicerViewModel::saveCustomPrintProfile,
                                    onDeleteCustomProfile = slicerViewModel::deleteCustomPrintProfile,
                                    onInfillChange = slicerViewModel::setInfill,
                                    onInfillPatternChange = slicerViewModel::setInfillPattern,
                                    onSupportModeChange = slicerViewModel::setSupportMode,
                                    onSupportStructureChange = slicerViewModel::setSupportStructure,
                                    onAdhesionChange = slicerViewModel::setAdhesion,
                                    onPrimeTowerChange = slicerViewModel::setPrimeTowerEnabled,
                                    onViewportModeChange = slicerViewModel::setViewportMode,
                                    onMaxVisibleLayerChange = slicerViewModel::setMaxVisibleLayer,
                                    onShowTravelMovesChange = slicerViewModel::setShowTravelMoves,
                                    onActiveLayerMoveChange = slicerViewModel::setActiveLayerMoveIndex,
                                    onToggleLayerPlayback = slicerViewModel::toggleLayerPlayback,
                                    onCyclePlaybackSpeed = slicerViewModel::cyclePlaybackSpeed,
                                    onRotateBy = slicerViewModel::rotateBy,
                                    onScaleChange = slicerViewModel::setScalePercent,
                                    onOffsetXChange = slicerViewModel::setOffsetX,
                                    onOffsetYChange = slicerViewModel::setOffsetY,
                                    onResetTransform = slicerViewModel::resetTransform,
                                    onSlice = { slicerViewModel.startSlice(printerState.detail) },
                                    onCancelSlice = slicerViewModel::cancelSlice,
                                    onPrintGcode = { file ->
                                        val usedTools = slicerState.parts
                                            .flatMap { it.effectiveToolheads() }
                                            .distinct()
                                            .sorted()
                                            .ifEmpty { listOf(0) }
                                        val slots = printerState.detail?.matlStationInfo?.slotInfos.orEmpty()
                                        val mappings = usedTools.map { t ->
                                            val slot = slots.firstOrNull { it.slotId == t + 1 }
                                            val partColor = slicerState.parts
                                                .firstOrNull { it.toolhead == t && !it.sourceColorHex.isNullOrBlank() }
                                                ?.sourceColorHex
                                            val slotColor = slot?.materialColor?.ifBlank { null } ?: partColor ?: "#FFFFFF"
                                            MaterialMappingEntry(
                                                toolId = t,
                                                slotId = t + 1,
                                                materialName = slot?.materialName?.ifBlank { "PLA" } ?: "PLA",
                                                toolMaterialColor = partColor ?: slotColor,
                                                slotMaterialColor = slotColor
                                            )
                                        }
                                        scope.launch { pagerState.animateScrollToPage(0) }
                                        printerViewModel.uploadFileUri(
                                            uri = Uri.fromFile(file),
                                            materialMappings = mappings,
                                            gcodeToolCnt = maxOf(1, usedTools.size),
                                            printNowOverride = true
                                        )
                                    },
                                    onSaveGcodeToPhone = { file ->
                                        pendingGcodeFileToSave = file
                                        saveGcodeLauncher.launch(file.name)
                                    }
                                )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        intent ?: return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> null
        }
        if (uri != null) {
            importUriToSlicer(uri, switchToSlicer = true)
        }
    }

    private fun importUriToSlicer(uri: Uri, switchToSlicer: Boolean) {
        if (switchToSlicer) {
            pendingSwitchToSlicer = true
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val fileName = queryDisplayName(uri) ?: "model.3mf"
            val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val tmpFile = File(cacheDir, "import_${System.currentTimeMillis()}_$safeName")
            val copied = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    tmpFile.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                } ?: error("Cannot open file")
            }.isSuccess
            withContext(Dispatchers.Main) {
                if (copied && tmpFile.exists()) {
                    slicerViewModel.importDownloadedFile(tmpFile)
                } else {
                    slicerViewModel.importModelUri(uri)
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "content") {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        }
        return uri.lastPathSegment
    }
}
