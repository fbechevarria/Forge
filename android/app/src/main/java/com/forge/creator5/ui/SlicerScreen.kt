package com.forge.creator5.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.forge.creator5.lan.Creator5Detail
import com.forge.creator5.slicer.AdhesionMode
import com.forge.creator5.slicer.BoundingBox
import com.forge.creator5.slicer.InfillPattern
import com.forge.creator5.slicer.MeshPart
import com.forge.creator5.slicer.ModelComplexityAnalyzer
import com.forge.creator5.slicer.StlUtils
import com.forge.creator5.slicer.SupportMode
import com.forge.creator5.slicer.SupportStructure
import com.forge.creator5.slicer.VirtualColorMix
import java.io.File

@Composable
fun SlicerScreen(
    state: SlicerUiState,
    printerDetail: Creator5Detail?,
    onImportModel: () -> Unit,
    onClearAll: () -> Unit,
    onDuplicateGroup: () -> Unit,
    onAutoArrange: () -> Unit,
    onSelectGroup: (String) -> Unit,
    onAssignToolhead: (String, Int) -> Unit,
    onAssignVirtualMix: (String, VirtualColorMix?) -> Unit,
    onRemovePart: (String) -> Unit,
    onSelectMachineProfile: (String) -> Unit,
    onSelectPrintProfile: (String) -> Unit,
    onSaveCustomProfile: (String) -> Unit,
    onDeleteCustomProfile: (String) -> Unit,
    onInfillChange: (Int) -> Unit,
    onInfillPatternChange: (InfillPattern) -> Unit,
    onSupportModeChange: (SupportMode) -> Unit,
    onSupportStructureChange: (SupportStructure) -> Unit,
    onAdhesionChange: (AdhesionMode) -> Unit,
    onPrimeTowerChange: (Boolean) -> Unit,
    onViewportModeChange: (ViewportMode) -> Unit,
    onMaxVisibleLayerChange: (Int) -> Unit,
    onShowTravelMovesChange: (Boolean) -> Unit,
    onActiveLayerMoveChange: (Int) -> Unit,
    onToggleLayerPlayback: () -> Unit,
    onCyclePlaybackSpeed: () -> Unit,
    onRotateBy: (Float, Float, Float) -> Unit,
    onScaleChange: (Float) -> Unit,
    onOffsetXChange: (Float) -> Unit,
    onOffsetYChange: (Float) -> Unit,
    onResetTransform: () -> Unit,
    onSlice: () -> Unit,
    onCancelSlice: () -> Unit,
    onPrintGcode: (File) -> Unit,
    onSaveGcodeToPhone: (File) -> Unit
) {
    val machine = state.selectedMachineProfile
    val toolCount = machine.toolheadCount.coerceAtLeast(1)
    val slots = printerDetail?.matlStationInfo?.slotInfos.orEmpty()
    val loadedToolheads: Set<Int> = if (slots.isEmpty()) {
        (0 until toolCount).toSet() // Allow all when printer is offline/unknown
    } else {
        slots.filter { it.hasFilament }
            .map { (it.slotId - 1).coerceIn(0, toolCount - 1) }
            .toSet()
            .ifEmpty { setOf(0) }
    }

    val slotColors = (0 until toolCount).map { idx ->
        val printerHex = slots
            .firstOrNull { it.slotId == idx + 1 && it.hasFilament }
            ?.materialColor
            ?.ifBlank { null }
        val modelHex = if (slots.isEmpty()) {
            state.parts.firstOrNull { it.toolhead == idx && !it.sourceColorHex.isNullOrBlank() }?.sourceColorHex
        } else {
            null
        }
        // Render using the printer's loaded toolhead colors when connected;
        // fall back to the .3mf color only when offline.
        parseToolColor(printerHex ?: modelHex, idx)
    }

    val partPreviewColors: Map<String, Color> = remember(state.parts, slotColors) {
        buildMap {
            for (part in state.parts) {
                val mix = part.virtualMix ?: continue
                val c1 = slotColors.getOrElse(mix.primaryToolhead) { Color.White }
                val c2 = slotColors.getOrElse(mix.secondaryToolhead) { Color.Gray }
                val r = mix.primaryRatio.coerceIn(0.05f, 0.95f)
                put(
                    part.id,
                    Color(
                        red = c1.red * r + c2.red * (1f - r),
                        green = c1.green * r + c2.green * (1f - r),
                        blue = c1.blue * r + c2.blue * (1f - r),
                        alpha = 1f
                    )
                )
            }
        }
    }

    val modelWarning = remember(state.parts, state.transform, state.activePrintProfile) {
        ModelComplexityAnalyzer.analyzeModel(state.parts, state.transform, state.activePrintProfile)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Mobile Slicer", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    val bedDims = "${machine.bedWidthMm.toInt()}×${machine.bedDepthMm.toInt()}×${machine.bedHeightMm.toInt()} mm"
                    val toolsLabel = if (toolCount > 1) "$toolCount Toolheads" else "1 Toolhead"
                    val chamberSuffix = if (machine.supportsActiveChamber) " • Heated Chamber" else ""
                    Text(
                        "${machine.displayName} • $bedDims • $toolsLabel$chamberSuffix",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                when {
                    state.parts.isEmpty() -> {
                        Button(
                            onClick = onImportModel,
                            enabled = !state.isImporting && !state.isSlicing
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add")
                        }
                    }
                    state.isSlicing -> {
                        OutlinedButton(onClick = onCancelSlice) {
                            Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Cancel")
                        }
                    }
                    else -> {
                        Button(
                            onClick = onSlice,
                            enabled = !state.isImporting && !state.isArranging
                        ) {
                            Icon(Icons.Default.Layers, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Slice")
                        }
                    }
                }
            }
        }

        state.engineInitError?.let { initErr ->
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF332611)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "PrusaSlicer native engine unavailable: $initErr",
                        color = Color(0xFFFCD34D),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        state.errorMessage?.let { err ->
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF3B1518)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = err,
                        color = Color(0xFFFCA5A5),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        val activeWarningText = state.previewWarning ?: modelWarning?.message
        val activeWarningTitle = if (state.previewWarning != null) {
            "Large G-code Notice"
        } else {
            modelWarning?.title ?: ""
        }
        if (activeWarningText != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF332611)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = Color(0xFFFBBF24),
                            modifier = Modifier.size(20.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = activeWarningTitle,
                                color = Color(0xFFFBBF24),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = activeWarningText,
                                color = Color(0xFFFCD34D),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }

        if (state.parts.isNotEmpty() || state.gcodePreview != null) {
            item {
                Viewport3DCard(
                    state = state,
                    slotColors = slotColors,
                    partPreviewColors = partPreviewColors,
                    onViewportModeChange = onViewportModeChange,
                    onMaxVisibleLayerChange = onMaxVisibleLayerChange,
                    onShowTravelMovesChange = onShowTravelMovesChange,
                    onActiveLayerMoveChange = onActiveLayerMoveChange,
                    onToggleLayerPlayback = onToggleLayerPlayback,
                    onCyclePlaybackSpeed = onCyclePlaybackSpeed,
                    onClearAll = onClearAll,
                    onDuplicateGroup = onDuplicateGroup,
                    onAutoArrange = onAutoArrange
                )
            }
        }

        if (state.parts.isNotEmpty()) {
            item {
                TransformControlsCard(
                    state = state,
                    onRotateBy = onRotateBy,
                    onScaleChange = onScaleChange,
                    onOffsetXChange = onOffsetXChange,
                    onOffsetYChange = onOffsetYChange,
                    onResetTransform = onResetTransform
                )
            }
        }

        if (state.parts.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.Layers,
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text("Load a model", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Import your model to the build plate.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            val multiGroup = state.parts.map { it.groupId }.distinct().size > 1
            items(state.parts, key = { it.id }) { part ->
                MeshPartCard(
                    part = part,
                    toolheadCount = toolCount,
                    slotColors = slotColors,
                    loadedToolheads = loadedToolheads,
                    partPreviewColors = partPreviewColors,
                    isSelectedGroup = multiGroup && part.groupId == state.selectedGroupId,
                    onSelectGroup = { onSelectGroup(part.groupId) },
                    onAssignToolhead = { t -> onAssignToolhead(part.id, t) },
                    onAssignVirtualMix = { mix -> onAssignVirtualMix(part.id, mix) },
                    onRemove = { onRemovePart(part.id) }
                )
            }
        }

        item {
            SliceSettingsCard(
                state = state,
                onSelectMachineProfile = onSelectMachineProfile,
                onSelectPrintProfile = onSelectPrintProfile,
                onSaveCustomProfile = onSaveCustomProfile,
                onDeleteCustomProfile = onDeleteCustomProfile,
                onInfillChange = onInfillChange,
                onInfillPatternChange = onInfillPatternChange,
                onSupportModeChange = onSupportModeChange,
                onSupportStructureChange = onSupportStructureChange,
                onAdhesionChange = onAdhesionChange,
                onPrimeTowerChange = onPrimeTowerChange
            )
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (state.isSlicing) {
                        Text(
                            "${state.sliceStage} (${(state.sliceProgress * 100).toInt()}%)",
                            style = MaterialTheme.typography.labelMedium
                        )
                        LinearProgressIndicator(
                            progress = { state.sliceProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedButton(onClick = onCancelSlice, modifier = Modifier.fillMaxWidth()) {
                            Text("Cancel Slicing")
                        }
                    } else {
                        Button(
                            onClick = onSlice,
                            enabled = state.parts.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Slice on Device")
                        }
                    }

                    state.sliceResult?.let { res ->
                        val h = res.estimatedTimeSeconds / 3600
                        val m = (res.estimatedTimeSeconds % 3600) / 60
                        Text(
                            text = "Sliced: ${res.layerCount} layers • ${h}h ${m}m • ${"%.2f".format(res.filamentUsedMeters)}m filament",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF6EE7B7)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = { onPrintGcode(res.gcodeFile) },
                                enabled = !state.isSavingGcode,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Print", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = { onSaveGcodeToPhone(res.gcodeFile) },
                                enabled = !state.isSavingGcode,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (state.isSavingGcode) "Saving..." else "Save G-code",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        state.saveStatusMessage?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF6EE7B7)
                            )
                        }
                    }
                }
            }
        }
        }

        // Floating loading overlay while unpacking/positioning .3mf or .stl files
        if (state.isImporting) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.65f)),
                contentAlignment = Alignment.Center
            ) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 28.dp, vertical = 22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = "Loading 3D model...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Unpacking meshes, colors & plate positions",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MeshPartCard(
    part: MeshPart,
    toolheadCount: Int,
    slotColors: List<Color>,
    partPreviewColors: Map<String, Color>,
    loadedToolheads: Set<Int>,
    isSelectedGroup: Boolean,
    onSelectGroup: () -> Unit,
    onAssignToolhead: (Int) -> Unit,
    onAssignVirtualMix: (VirtualColorMix?) -> Unit,
    onRemove: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isSelectedGroup) {
                    Modifier.border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onSelectGroup)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (!part.isNegativePart) {
                            val swatchColor = partPreviewColors[part.id]
                                ?: slotColors.getOrElse(part.toolhead) { Color.Gray }
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(swatchColor)
                                    .border(1.dp, Color.White.copy(alpha = 0.6f), CircleShape)
                            )
                        }
                        Text(part.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (part.isNegativePart) {
                            Text(
                                text = "Negative",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFFCA5A5),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xFF7F1D1D).copy(alpha = 0.55f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        "${"%.1f".format(part.bounds.sizeX)}×${"%.1f".format(part.bounds.sizeY)}×${"%.1f".format(part.bounds.sizeZ)} mm • ${part.triangleCount} tris" +
                            (if (part.isNegativePart) " • Cutout volume" else part.sourceColorHex?.let { " • 3MF $it" } ?: ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onRemove) {
                    Icon(Icons.Default.Delete, contentDescription = "Remove part")
                }
            }

            if (part.triangleCount > 500_000) {
                Text(
                    "High-poly mesh (>500k triangles) — slicing may take longer on mobile.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFBBF24)
                )
            }

            if (toolheadCount > 1 && !part.isNegativePart) {
                val activeMix = part.virtualMix
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (t in 0 until toolheadCount) {
                        val isLoaded = t in loadedToolheads
                        val selected = activeMix == null && part.toolhead == t
                        Row(
                            modifier = Modifier
                                .alpha(if (isLoaded) 1f else 0.35f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (selected && isLoaded) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceVariant
                                )
                                .border(
                                    width = if (selected && isLoaded) 1.5.dp else 0.dp,
                                    color = if (selected && isLoaded) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp)
                                )
                                .clickable(enabled = isLoaded) { onAssignToolhead(t) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(if (isLoaded) slotColors.getOrElse(t) { Color.Gray } else Color.Transparent)
                                    .border(1.dp, if (isLoaded) Color.White.copy(alpha = 0.5f) else Color.Gray, CircleShape)
                            )
                            Text(
                                text = "T$t",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (loadedToolheads.size >= 2) {
                        val mixSelected = activeMix != null
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (mixSelected) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceVariant
                                )
                                .border(
                                    width = if (mixSelected) 1.5.dp else 0.dp,
                                    color = if (mixSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp)
                                )
                                .clickable {
                                    if (mixSelected) {
                                        onAssignVirtualMix(null)
                                    } else {
                                        val sorted = loadedToolheads.sorted()
                                        val p = part.toolhead.takeIf { it in loadedToolheads } ?: sorted.first()
                                        val s = sorted.firstOrNull { it != p } ?: sorted.last()
                                        onAssignVirtualMix(VirtualColorMix(p, s, 0.5f))
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Mix",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                if (activeMix != null && loadedToolheads.size >= 2) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .padding(8.dp)
                    ) {
                        Text(
                            "Virtual Layer Blend (alternating layers: T${activeMix.primaryToolhead} + T${activeMix.secondaryToolhead})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("B:", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                            for (t in loadedToolheads.sorted()) {
                                val isSec = activeMix.secondaryToolhead == t
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (isSec) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                                        .border(
                                            width = if (isSec) 1.dp else 0.dp,
                                            color = if (isSec) MaterialTheme.colorScheme.primary else Color.Transparent,
                                            shape = RoundedCornerShape(6.dp)
                                        )
                                        .clickable {
                                            val newP = if (t == activeMix.primaryToolhead) {
                                                loadedToolheads.firstOrNull { it != t } ?: activeMix.primaryToolhead
                                            } else {
                                                activeMix.primaryToolhead
                                            }
                                            onAssignVirtualMix(activeMix.copy(primaryToolhead = newP, secondaryToolhead = t))
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(slotColors.getOrElse(t) { Color.Gray })
                                        )
                                        Text("T$t", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Ratio:", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                            listOf(0.25f to "25/75", 0.50f to "50/50", 0.75f to "75/25").forEach { (ratio, label) ->
                                val selectedRatio = kotlin.math.abs(activeMix.primaryRatio - ratio) < 0.05f
                                FilterChip(
                                    selected = selectedRatio,
                                    onClick = { onAssignVirtualMix(activeMix.copy(primaryRatio = ratio)) },
                                    label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SliceSettingsCard(
    state: SlicerUiState,
    onSelectMachineProfile: (String) -> Unit,
    onSelectPrintProfile: (String) -> Unit,
    onSaveCustomProfile: (String) -> Unit,
    onDeleteCustomProfile: (String) -> Unit,
    onInfillChange: (Int) -> Unit,
    onInfillPatternChange: (InfillPattern) -> Unit,
    onSupportModeChange: (SupportMode) -> Unit,
    onSupportStructureChange: (SupportStructure) -> Unit,
    onAdhesionChange: (AdhesionMode) -> Unit,
    onPrimeTowerChange: (Boolean) -> Unit
) {
    val machine = state.selectedMachineProfile
    val profile = state.activePrintProfile
    var showSaveDialog by remember { mutableStateOf(false) }
    var newProfileName by remember { mutableStateOf("") }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("Save Print Profile") },
            text = {
                OutlinedTextField(
                    value = newProfileName,
                    onValueChange = { newProfileName = it },
                    label = { Text("Profile Name") },
                    placeholder = { Text("e.g. Fast Multicolor") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newProfileName.isNotBlank()) {
                            onSaveCustomProfile(newProfileName)
                            newProfileName = ""
                            showSaveDialog = false
                        }
                    },
                    enabled = newProfileName.isNotBlank()
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Profiles & Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            Text("Printer Profile", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.machineProfiles.forEach { m ->
                    FilterChip(
                        selected = m.id == machine.id,
                        onClick = { onSelectMachineProfile(m.id) },
                        label = { Text(m.displayName) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val modSuffix = if (state.isProfileModified) " (Modified)" else ""
                Text("Print Profile$modSuffix", style = MaterialTheme.typography.labelMedium)
                TextButton(
                    onClick = {
                        newProfileName = if (state.isProfileModified) "${profile.name} Custom" else ""
                        showSaveDialog = true
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(if (state.isProfileModified) "Save As..." else "New Profile")
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.printProfiles.forEach { p ->
                    val isSelected = p.id == state.selectedPrintProfileId
                    FilterChip(
                        selected = isSelected,
                        onClick = { onSelectPrintProfile(p.id) },
                        label = { Text(p.name, maxLines = 1) },
                        trailingIcon = if (!p.isBuiltIn && isSelected) {
                            {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Delete profile",
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clickable { onDeleteCustomProfile(p.id) }
                                )
                            }
                        } else {
                            null
                        }
                    )
                }
            }
            Text(
                text = "Layer ${profile.layerHeight}mm • ${profile.wallLineCount} walls • ${profile.printSpeed}mm/s",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text("Infill: ${profile.infillPercent}%", style = MaterialTheme.typography.labelMedium)
            Slider(
                value = profile.infillPercent.toFloat(),
                onValueChange = { onInfillChange(it.toInt()) },
                valueRange = 0f..100f,
                steps = 19
            )

            Text("Infill Pattern", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                InfillPattern.entries.forEach { pattern ->
                    FilterChip(
                        selected = profile.infillPattern == pattern,
                        onClick = { onInfillPatternChange(pattern) },
                        label = { Text(pattern.displayName) }
                    )
                }
            }

            Text("Supports", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SupportMode.entries.forEach { m ->
                    FilterChip(
                        selected = profile.supportMode == m,
                        onClick = { onSupportModeChange(m) },
                        label = { Text(m.displayName, fontSize = 11.sp, maxLines = 1) }
                    )
                }
            }

            if (profile.supportMode != SupportMode.NONE) {
                Text("Support Style", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SupportStructure.entries.forEach { st ->
                        FilterChip(
                            selected = profile.supportStructure == st,
                            onClick = { onSupportStructureChange(st) },
                            label = { Text(st.displayName) }
                        )
                    }
                }
            }

            Text("Bed Adhesion", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AdhesionMode.entries.forEach { a ->
                    FilterChip(
                        selected = profile.adhesion == a,
                        onClick = { onAdhesionChange(a) },
                        label = { Text(a.displayName) }
                    )
                }
            }

            if (machine.toolheadCount > 1) {
                val usedToolCount = state.parts.flatMap { it.effectiveToolheads(machine.toolheadCount - 1) }.distinct().size
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Prime Tower", style = MaterialTheme.typography.labelMedium)
                        Text(
                            text = if (usedToolCount > 1) {
                                "Re-primes nozzle pressure after toolhead switches"
                            } else {
                                "Auto-used only when 2+ toolheads are assigned"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = profile.primeTowerEnabled,
                        onCheckedChange = onPrimeTowerChange
                    )
                }
            }
        }
    }
}

@Composable
private fun Viewport3DCard(
    state: SlicerUiState,
    slotColors: List<Color>,
    partPreviewColors: Map<String, Color>,
    onViewportModeChange: (ViewportMode) -> Unit,
    onMaxVisibleLayerChange: (Int) -> Unit,
    onShowTravelMovesChange: (Boolean) -> Unit,
    onActiveLayerMoveChange: (Int) -> Unit,
    onToggleLayerPlayback: () -> Unit,
    onCyclePlaybackSpeed: () -> Unit,
    onClearAll: () -> Unit,
    onDuplicateGroup: () -> Unit,
    onAutoArrange: () -> Unit
) {
    val hasSliced = state.gcodePreview != null && state.gcodePreview.layers.isNotEmpty()
    val totalLayers = state.gcodePreview?.layers?.size ?: 0

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("3D Plate", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = state.viewportMode == ViewportMode.MODEL_3D,
                        onClick = { onViewportModeChange(ViewportMode.MODEL_3D) },
                        label = { Text("Model", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = state.viewportMode == ViewportMode.SLICED_LAYERS,
                        onClick = { if (hasSliced) onViewportModeChange(ViewportMode.SLICED_LAYERS) },
                        enabled = hasSliced,
                        label = { Text("Sliced", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = false,
                        onClick = onClearAll,
                        label = { Text("Clear", fontSize = 12.sp, color = Color(0xFFFCA5A5)) }
                    )
                }
            }

            if (state.isSlicing) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = state.sliceStage.ifBlank { "Slicing..." },
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "${(state.sliceProgress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    LinearProgressIndicator(
                        progress = { state.sliceProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            val machine = state.selectedMachineProfile
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(270.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0A0C10))
            ) {
                BuildPlate3DView(
                    parts = state.parts,
                    slotColors = slotColors,
                    partPreviewColors = partPreviewColors,
                    transform = state.transform,
                    mode = state.viewportMode,
                    gcodePreview = state.gcodePreview,
                    maxVisibleLayer = state.maxVisibleLayer,
                    showTravelMoves = state.showTravelMoves,
                    activeLayerMoveLimit = state.activeLayerMoveIndex,
                    bedWidthMm = machine.bedWidthMm.toFloat(),
                    bedDepthMm = machine.bedDepthMm.toFloat(),
                    modifier = Modifier.fillMaxSize()
                )
            }

            Text(
                text = "Drag to orbit • Pinch to zoom (${machine.bedWidthMm.toInt()}×${machine.bedDepthMm.toInt()} mm ${machine.displayName} bed)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (state.parts.isNotEmpty()) {
                val actionsEnabled = !state.isImporting && !state.isSlicing && !state.isArranging
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onDuplicateGroup,
                        enabled = actionsEnabled,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Duplicate", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = onAutoArrange,
                        enabled = actionsEnabled,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Auto Arrange", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            if (state.viewportMode == ViewportMode.SLICED_LAYERS && totalLayers > 0) {
                val maxIdx = (totalLayers - 1).coerceAtLeast(0)
                val clamped = state.maxVisibleLayer.coerceIn(0, maxIdx)
                val zMm = state.gcodePreview?.layers?.getOrNull(clamped)?.zHeight ?: 0f

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Layer ${clamped + 1} / $totalLayers  •  Z = ${"%.2f".format(zMm)} mm",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { onMaxVisibleLayerChange((clamped - 1).coerceAtLeast(0)) },
                            enabled = clamped > 0,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Text("-1")
                        }
                        OutlinedButton(
                            onClick = { onMaxVisibleLayerChange((clamped + 1).coerceAtMost(maxIdx)) },
                            enabled = clamped < maxIdx,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Text("+1")
                        }
                    }
                }
                if (maxIdx > 0) {
                    Slider(
                        value = clamped.toFloat(),
                        onValueChange = { onMaxVisibleLayerChange(it.toInt()) },
                        valueRange = 0f..maxIdx.toFloat()
                    )
                }

                val activeLayer = state.gcodePreview?.layers?.getOrNull(clamped)
                val activeMoveCount = activeLayer?.moveCount ?: 0
                if (activeMoveCount > 0) {
                    val clampedMove = state.activeLayerMoveIndex.coerceIn(0, activeMoveCount)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = onToggleLayerPlayback,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) {
                                Icon(
                                    imageVector = if (state.isLayerPlaybackRunning) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = if (state.isLayerPlaybackRunning) "Pause toolhead" else "Play toolhead",
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (state.isLayerPlaybackRunning) "Pause" else "Play", fontSize = 12.sp)
                            }
                            FilterChip(
                                selected = false,
                                onClick = onCyclePlaybackSpeed,
                                label = { Text("${state.playbackSpeed}x", fontSize = 12.sp) }
                            )
                            FilterChip(
                                selected = state.showTravelMoves,
                                onClick = { onShowTravelMovesChange(!state.showTravelMoves) },
                                label = { Text("Travel", fontSize = 12.sp) }
                            )
                        }
                        Text(
                            text = "Move $clampedMove / $activeMoveCount",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Slider(
                        value = clampedMove.toFloat(),
                        onValueChange = { onActiveLayerMoveChange(it.toInt()) },
                        valueRange = 0f..activeMoveCount.toFloat()
                    )
                }
            }
        }
    }
}

@Composable
private fun TransformControlsCard(
    state: SlicerUiState,
    onRotateBy: (Float, Float, Float) -> Unit,
    onScaleChange: (Float) -> Unit,
    onOffsetXChange: (Float) -> Unit,
    onOffsetYChange: (Float) -> Unit,
    onResetTransform: () -> Unit
) {
    val t = state.transform
    val combined = BoundingBox(
        minX = state.parts.minOf { it.bounds.minX },
        minY = state.parts.minOf { it.bounds.minY },
        minZ = state.parts.minOf { it.bounds.minZ },
        maxX = state.parts.maxOf { it.bounds.maxX },
        maxY = state.parts.maxOf { it.bounds.maxY },
        maxZ = state.parts.maxOf { it.bounds.maxZ }
    )
    val rotated = StlUtils.computeRotatedBounds(combined, t)

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Orient, Scale & Move", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Size: ${"%.1f".format(rotated.sizeX)} × ${"%.1f".format(rotated.sizeY)} × ${"%.1f".format(rotated.sizeZ)} mm",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(onClick = onResetTransform, enabled = !t.isIdentity) {
                    Text("Reset")
                }
            }

            // Rotate 90° buttons
            Text(
                "Rotate (X ${t.rotX.toInt()}° • Y ${t.rotY.toInt()}° • Z ${t.rotZ.toInt()}°)",
                style = MaterialTheme.typography.labelMedium
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(onClick = { onRotateBy(90f, 0f, 0f) }, modifier = Modifier.weight(1f)) {
                    Text("X +90°")
                }
                OutlinedButton(onClick = { onRotateBy(0f, 90f, 0f) }, modifier = Modifier.weight(1f)) {
                    Text("Y +90°")
                }
                OutlinedButton(onClick = { onRotateBy(0f, 0f, 90f) }, modifier = Modifier.weight(1f)) {
                    Text("Z +90°")
                }
            }

            // Scale slider + quick presets
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Scale: ${t.scalePercent.toInt()}%", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(50f, 100f, 150f).forEach { pct ->
                        FilterChip(
                            selected = t.scalePercent.toInt() == pct.toInt(),
                            onClick = { onScaleChange(pct) },
                            label = { Text("${pct.toInt()}%") }
                        )
                    }
                }
            }
            Slider(
                value = t.scalePercent.coerceIn(25f, 250f),
                onValueChange = { onScaleChange((it / 5f).toInt() * 5f) },
                valueRange = 25f..250f
            )

            // Move X & Y sliders
            val machine = state.selectedMachineProfile
            val rangeX = (machine.bedCenterX - 20f).coerceAtLeast(20f)
            val rangeY = (machine.bedCenterY - 20f).coerceAtLeast(20f)
            Text(
                "Move X: ${if (t.offsetX >= 0) "+" else ""}${t.offsetX.toInt()} mm (Center = ${machine.bedCenterX.toInt()} mm)",
                style = MaterialTheme.typography.labelMedium
            )
            Slider(
                value = t.offsetX.coerceIn(-rangeX, rangeX),
                onValueChange = { onOffsetXChange(it.toInt().toFloat()) },
                valueRange = -rangeX..rangeX
            )

            Text(
                "Move Y: ${if (t.offsetY >= 0) "+" else ""}${t.offsetY.toInt()} mm (Center = ${machine.bedCenterY.toInt()} mm)",
                style = MaterialTheme.typography.labelMedium
            )
            Slider(
                value = t.offsetY.coerceIn(-rangeY, rangeY),
                onValueChange = { onOffsetYChange(it.toInt().toFloat()) },
                valueRange = -rangeY..rangeY
            )
        }
    }
}

private fun parseToolColor(hex: String?, index: Int): Color {
    if (!hex.isNullOrBlank()) {
        val parsed = runCatching {
            val clean = hex.removePrefix("#")
            Color(0xFF000000L or clean.toLong(16))
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return listOf(Color(0xFFFFFFFF), Color(0xFF38BDF8), Color(0xFFFF6B35), Color(0xFF1B1B1B))[index % 4]
}

