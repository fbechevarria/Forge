package com.forge.creator5.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Save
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.forge.creator5.slicer.MeshPart
import com.forge.creator5.slicer.QualityPreset
import com.forge.creator5.slicer.StlUtils
import com.forge.creator5.slicer.SupportMode
import com.forge.creator5.slicer.SupportStructure
import java.io.File

@Composable
fun SlicerScreen(
    state: SlicerUiState,
    printerDetail: Creator5Detail?,
    onImportModel: () -> Unit,
    onClearAll: () -> Unit,
    onAssignToolhead: (String, Int) -> Unit,
    onRemovePart: (String) -> Unit,
    onQualityChange: (QualityPreset) -> Unit,
    onInfillChange: (Int) -> Unit,
    onSupportModeChange: (SupportMode) -> Unit,
    onSupportStructureChange: (SupportStructure) -> Unit,
    onAdhesionChange: (AdhesionMode) -> Unit,
    onPrimeTowerChange: (Boolean) -> Unit,
    onViewportModeChange: (ViewportMode) -> Unit,
    onMaxVisibleLayerChange: (Int) -> Unit,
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
    val slots = printerDetail?.matlStationInfo?.slotInfos.orEmpty()
    val loadedToolheads: Set<Int> = if (slots.isEmpty()) {
        setOf(0, 1, 2, 3) // Allow all when printer is offline/unknown
    } else {
        slots.filter { it.hasFilament }.map { (it.slotId - 1).coerceIn(0, 3) }.toSet().ifEmpty { setOf(0) }
    }

    val slotColors = (0..3).map { idx ->
        val printerHex = slots
            .firstOrNull { it.slotId == idx + 1 && it.hasFilament }
            ?.materialColor
            ?.ifBlank { null }
        val modelHex = state.parts.firstOrNull { it.toolhead == idx && !it.sourceColorHex.isNullOrBlank() }?.sourceColorHex
        // Always render using the Creator 5's actual loaded toolhead color when connected;
        // fall back to the .3mf color only if the printer is offline.
        parseToolColor(printerHex ?: modelHex, idx)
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
                Column {
                    Text("Mobile Slicer", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        "Creator 5 • 256×256×256 mm • 4 Toolheads",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(onClick = onImportModel, enabled = !state.isImporting && !state.isSlicing) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                }
            }
        }

        if (!state.engineReady) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF332611)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Native CuraEngine binary (libcuraengine.so) not bundled yet. Run native/curaengine-android/build_curaengine_android.sh to enable on-device slicing.",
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

        if (state.parts.isNotEmpty() || state.gcodePreview != null) {
            item {
                Viewport3DCard(
                    state = state,
                    slotColors = slotColors,
                    onViewportModeChange = onViewportModeChange,
                    onMaxVisibleLayerChange = onMaxVisibleLayerChange,
                    onClearAll = onClearAll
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
                        Text("No models on build plate", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Import a single .stl, multiple .stl parts, or a multi-color .3mf to assign Creator 5 toolheads (T0–T3).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(state.parts, key = { it.id }) { part ->
                MeshPartCard(
                    part = part,
                    slotColors = slotColors,
                    loadedToolheads = loadedToolheads,
                    onAssignToolhead = { t -> onAssignToolhead(part.id, t) },
                    onRemove = { onRemovePart(part.id) }
                )
            }
        }

        item {
            SliceSettingsCard(
                state = state,
                onQualityChange = onQualityChange,
                onInfillChange = onInfillChange,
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
    slotColors: List<Color>,
    loadedToolheads: Set<Int>,
    onAssignToolhead: (Int) -> Unit,
    onRemove: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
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
                        part.sourceColorHex?.let { hex ->
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(parseToolColor(hex, part.toolhead))
                                    .border(1.dp, Color.White.copy(alpha = 0.6f), CircleShape)
                            )
                        }
                        Text(part.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(
                        "${"%.1f".format(part.bounds.sizeX)}×${"%.1f".format(part.bounds.sizeY)}×${"%.1f".format(part.bounds.sizeZ)} mm • ${part.triangleCount} tris" +
                            (part.sourceColorHex?.let { " • 3MF $it" } ?: ""),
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

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (t in 0..3) {
                    val isLoaded = t in loadedToolheads
                    val selected = part.toolhead == t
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
                                .background(if (isLoaded) slotColors[t] else Color.Transparent)
                                .border(1.dp, if (isLoaded) Color.White.copy(alpha = 0.5f) else Color.Gray, CircleShape)
                        )
                        Text(
                            text = if (isLoaded) "T$t" else "T$t",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SliceSettingsCard(
    state: SlicerUiState,
    onQualityChange: (QualityPreset) -> Unit,
    onInfillChange: (Int) -> Unit,
    onSupportModeChange: (SupportMode) -> Unit,
    onSupportStructureChange: (SupportStructure) -> Unit,
    onAdhesionChange: (AdhesionMode) -> Unit,
    onPrimeTowerChange: (Boolean) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Print Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            Text("Quality", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QualityPreset.entries.forEach { q ->
                    FilterChip(
                        selected = state.quality == q,
                        onClick = { onQualityChange(q) },
                        label = { Text(q.name.lowercase().replaceFirstChar { it.uppercase() }) }
                    )
                }
            }

            Text("Infill: ${state.infillPercent}%", style = MaterialTheme.typography.labelMedium)
            Slider(
                value = state.infillPercent.toFloat(),
                onValueChange = { onInfillChange(it.toInt()) },
                valueRange = 0f..100f,
                steps = 19
            )

            Text("Supports", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SupportMode.entries.forEach { m ->
                    FilterChip(
                        selected = state.supportMode == m,
                        onClick = { onSupportModeChange(m) },
                        label = { Text(m.displayName, fontSize = 11.sp, maxLines = 1) }
                    )
                }
            }

            if (state.supportMode != SupportMode.NONE) {
                Text("Support Style", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SupportStructure.entries.forEach { st ->
                        FilterChip(
                            selected = state.supportStructure == st,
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
                        selected = state.adhesion == a,
                        onClick = { onAdhesionChange(a) },
                        label = { Text(a.displayName) }
                    )
                }
            }

            val usedToolCount = state.parts.map { it.toolhead }.distinct().size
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
                    checked = state.primeTowerEnabled,
                    onCheckedChange = onPrimeTowerChange
                )
            }
        }
    }
}

@Composable
private fun Viewport3DCard(
    state: SlicerUiState,
    slotColors: List<Color>,
    onViewportModeChange: (ViewportMode) -> Unit,
    onMaxVisibleLayerChange: (Int) -> Unit,
    onClearAll: () -> Unit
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
                    transform = state.transform,
                    mode = state.viewportMode,
                    gcodePreview = state.gcodePreview,
                    maxVisibleLayer = state.maxVisibleLayer,
                    modifier = Modifier.fillMaxSize()
                )
            }

            Text(
                text = "Drag to orbit • Pinch to zoom (256×256 mm Creator 5 bed)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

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
            Text(
                "Move X: ${if (t.offsetX >= 0) "+" else ""}${t.offsetX.toInt()} mm (Center = 128 mm)",
                style = MaterialTheme.typography.labelMedium
            )
            Slider(
                value = t.offsetX,
                onValueChange = { onOffsetXChange(it.toInt().toFloat()) },
                valueRange = -100f..100f
            )

            Text(
                "Move Y: ${if (t.offsetY >= 0) "+" else ""}${t.offsetY.toInt()} mm (Center = 128 mm)",
                style = MaterialTheme.typography.labelMedium
            )
            Slider(
                value = t.offsetY,
                onValueChange = { onOffsetYChange(it.toInt().toFloat()) },
                valueRange = -100f..100f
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

