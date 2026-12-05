package com.forge.creator5.ui

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.forge.creator5.lan.Creator5Detail
import com.forge.creator5.lan.FilamentSlotInfo
import com.forge.creator5.lan.MaterialMappingEntry
import com.forge.creator5.slicer.SavedSliceMatch
import com.forge.creator5.slicer.SavedSliceRecord
import com.forge.creator5.slicer.SlicedModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DownloadModelItem(
    val file: File,
    val pairedSlice: SavedSliceMatch?
)

@Composable
fun ModelsScreen(
    slicedModelStore: SlicedModelStore,
    libraryVersion: Int,
    printerDetail: Creator5Detail?,
    showMakerWorld: Boolean,
    onShowMakerWorldChange: (Boolean) -> Unit,
    onOpenInSlicer: (File, SavedSliceMatch?) -> Unit,
    onPrintPairedGcode: (File, List<MaterialMappingEntry>, Int) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var hasAllFilesAccess by remember { mutableStateOf(checkAllFilesAccess()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var isScanning by remember { mutableStateOf(false) }
    var items by remember { mutableStateOf<List<DownloadModelItem>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var pendingPrintItem by remember { mutableStateOf<DownloadModelItem?>(null) }
    var pendingDeleteItem by remember { mutableStateOf<DownloadModelItem?>(null) }

    val filteredItems = remember(items, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) items
        else items.filter { it.file.name.contains(q, ignoreCase = true) }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAllFilesAccess = checkAllFilesAccess()
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(hasAllFilesAccess, libraryVersion, refreshTick) {
        if (!hasAllFilesAccess) {
            items = emptyList()
            return@LaunchedEffect
        }
        isScanning = true
        items = withContext(Dispatchers.IO) {
            scanDownloadsModels(slicedModelStore)
        }
        isScanning = false
    }

    if (showMakerWorld) {
        ModelBrowserScreen(
            isVisible = true,
            initialUrl = "https://makerworld.com/en",
            saveToDownloads = true,
            onClose = {
                onShowMakerWorldChange(false)
                refreshTick++
            },
            onModelDownloaded = { downloadedFile ->
                onShowMakerWorldChange(false)
                refreshTick++
                onOpenInSlicer(downloadedFile, null)
            }
        )
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Models", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    val slicedCount = items.count { it.pairedSlice != null }
                    val subtitle = if (!hasAllFilesAccess) {
                        "Downloads folder access needed"
                    } else {
                        "${items.size} models in Downloads • $slicedCount sliced"
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (hasAllFilesAccess) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { onShowMakerWorldChange(true) }) {
                            Icon(Icons.Default.Public, contentDescription = "Browse MakerWorld")
                        }
                        IconButton(onClick = { refreshTick++ }, enabled = !isScanning) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh Downloads")
                        }
                    }
                }
            }
        }

        if (hasAllFilesAccess && items.isNotEmpty()) {
            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search models...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        if (!hasAllFilesAccess) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            Icons.Default.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text("Allow Downloads Access", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Grant All Files Access so Forge can list .3mf and .stl models from your Downloads folder and pair your sliced G-code files.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    val pkgIntent = Intent(
                                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                    runCatching { context.startActivity(pkgIntent) }
                                        .onFailure { runCatching { context.startActivity(fallback) } }
                                }
                            }
                        ) {
                            Text("Grant Access")
                        }
                    }
                }
            }
        } else if (isScanning && items.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
        } else if (items.isEmpty()) {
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
                        Text("No .3mf or .stl models found", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Download a .3mf or .stl model into your phone's Downloads folder, then tap Refresh.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else if (filteredItems.isEmpty()) {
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
                        Text("No models matching \"${searchQuery.trim()}\"", fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { searchQuery = "" }) {
                            Text("Clear Search")
                        }
                    }
                }
            }
        } else {
            items(filteredItems, key = { it.file.absolutePath }) { item ->
                DownloadModelCard(
                    item = item,
                    onOpenInSlicer = { onOpenInSlicer(item.file, item.pairedSlice) },
                    onPrint = { pendingPrintItem = item },
                    onDelete = { pendingDeleteItem = item }
                )
            }
        }
    }

    pendingPrintItem?.let { item ->
        val paired = item.pairedSlice
        if (paired != null) {
            SlotMappingConfirmDialog(
                modelName = item.file.nameWithoutExtension,
                record = paired.record,
                slots = printerDetail?.matlStationInfo?.slotInfos.orEmpty(),
                onDismiss = { pendingPrintItem = null },
                onConfirm = { mappings ->
                    pendingPrintItem = null
                    onPrintPairedGcode(paired.gcodeFile, mappings, maxOf(1, paired.record.usedToolheads.size))
                }
            )
        }
    }

    pendingDeleteItem?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingDeleteItem = null },
            title = { Text("Delete Model?", fontWeight = FontWeight.Bold) },
            text = {
                val extra = if (item.pairedSlice != null) " and its paired sliced G-code" else ""
                Text("Delete ${item.file.name}$extra from Downloads?")
            },
            confirmButton = {
                Button(
                    onClick = {
                        val target = item
                        pendingDeleteItem = null
                        scope.launch(Dispatchers.IO) {
                            slicedModelStore.deleteSliceForModel(target.file)
                            target.file.delete()
                            withContext(Dispatchers.Main) {
                                refreshTick++
                            }
                        }
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteItem = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun DownloadModelCard(
    item: DownloadModelItem,
    onOpenInSlicer: () -> Unit,
    onPrint: () -> Unit,
    onDelete: () -> Unit
) {
    val file = item.file
    val ext = file.extension.uppercase(Locale.US)
    val paired = item.pairedSlice

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val thumbBmp = remember(paired?.thumbnailFile?.absolutePath, paired?.record?.slicedAtEpochMs) {
                paired?.thumbnailFile?.let { f ->
                    runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (thumbBmp != null) {
                    Image(
                        bitmap = thumbBmp.asImageBitmap(),
                        contentDescription = "${file.nameWithoutExtension} sliced preview",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(8.dp))
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = file.nameWithoutExtension,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(ext, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                            if (paired != null) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color(0xFF133827))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = Color(0xFF6EE7B7),
                                        modifier = Modifier.size(11.dp)
                                    )
                                    Text("Sliced", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF6EE7B7))
                                }
                            }
                        }
                    }

                    Text(
                        text = "${formatFileSize(file.length())} • ${formatModifiedDate(file.lastModified())}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (paired != null) {
                val rec = paired.record
                val h = rec.estimatedTimeSeconds / 3600
                val m = (rec.estimatedTimeSeconds % 3600) / 60
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${rec.layerCount} layers • ${h}h ${m}m • ${"%.2f".format(rec.filamentUsedMeters)}m",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF6EE7B7)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        rec.usedToolheads.forEach { t ->
                            val col = parseHexColor(rec.toolColorsHex[t], t)
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(col)
                                    .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = onOpenInSlicer,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Layers, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("View Slice", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                   
                    Button(
                        onClick = onPrint,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Print", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                     IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Delete model and G-code",
                            tint = Color(0xFFFCA5A5)
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onOpenInSlicer,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Layers, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Load & Slice")
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Delete model",
                            tint = Color(0xFFFCA5A5)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SlotMappingConfirmDialog(
    modelName: String,
    record: SavedSliceRecord,
    slots: List<FilamentSlotInfo>,
    onDismiss: () -> Unit,
    onConfirm: (List<MaterialMappingEntry>) -> Unit
) {
    val usedTools = record.usedToolheads.ifEmpty { listOf(0) }
    val slotAssignments = remember(record.gcodeFileName) {
        mutableStateMapOf<Int, Int>().apply {
            usedTools.forEach { t ->
                val defaultSlot = (t + 1).coerceIn(1, 4)
                put(t, defaultSlot)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Confirm Filament Slots",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Print previously sliced $modelName",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                usedTools.forEach { toolId ->
                    val toolColorHex = record.toolColorsHex[toolId] ?: "#FFFFFF"
                    val toolColor = parseHexColor(toolColorHex, toolId)
                    val selectedSlotId = slotAssignments[toolId] ?: (toolId + 1).coerceIn(1, 4)

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(toolColor)
                                    .border(1.dp, Color.White.copy(alpha = 0.4f), CircleShape)
                            )
                            Text(
                                text = "Tool T$toolId → Slot $selectedSlotId",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            (1..4).forEach { slotId ->
                                val slotInfo = slots.firstOrNull { it.slotId == slotId }
                                val slotCol = parseHexColor(slotInfo?.materialColor?.ifBlank { null }, slotId - 1)
                                val hasFil = slotInfo?.hasFilament ?: true
                                FilterChip(
                                    selected = selectedSlotId == slotId,
                                    onClick = { slotAssignments[toolId] = slotId },
                                    modifier = Modifier.weight(1f),
                                    label = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(if (hasFil) slotCol else Color.Gray)
                                            )
                                            Text("S$slotId", fontSize = 11.sp, maxLines = 1)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val mappings = usedTools.map { toolId ->
                        val slotId = slotAssignments[toolId] ?: (toolId + 1).coerceIn(1, 4)
                        val slotInfo = slots.firstOrNull { it.slotId == slotId }
                        val toolHex = record.toolColorsHex[toolId] ?: "#FFFFFF"
                        val slotHex = slotInfo?.materialColor?.ifBlank { null } ?: toolHex
                        MaterialMappingEntry(
                            toolId = toolId,
                            slotId = slotId,
                            materialName = slotInfo?.materialName?.ifBlank { "PLA" } ?: "PLA",
                            toolMaterialColor = toolHex,
                            slotMaterialColor = slotHex
                        )
                    }
                    onConfirm(mappings)
                }
            ) {
                Text("Start Print")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun checkAllFilesAccess(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        true
    }
}

private fun scanDownloadsModels(store: SlicedModelStore): List<DownloadModelItem> {
    val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    if (downloadsDir == null || !downloadsDir.exists() || !downloadsDir.isDirectory) return emptyList()
    return downloadsDir.walkTopDown()
        .maxDepth(3)
        .onEnter { dir -> !dir.name.startsWith(".") }
        .filter { file ->
            file.isFile && !file.name.startsWith(".") &&
                file.extension.lowercase(Locale.US) in setOf("3mf", "stl")
        }
        .sortedByDescending { it.lastModified() }
        .map { file ->
            DownloadModelItem(
                file = file,
                pairedSlice = store.findSliceForModel(file)
            )
        }
        .toList()
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

private fun formatModifiedDate(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    return SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(epochMs))
}

private fun parseHexColor(hex: String?, index: Int): Color {
    if (!hex.isNullOrBlank()) {
        val parsed = runCatching {
            val clean = hex.trim().removePrefix("#")
            Color(0xFF000000L or clean.toLong(16))
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return listOf(Color(0xFFFFFFFF), Color(0xFF38BDF8), Color(0xFFFF6B35), Color(0xFF1B1B1B))[index % 4]
}
