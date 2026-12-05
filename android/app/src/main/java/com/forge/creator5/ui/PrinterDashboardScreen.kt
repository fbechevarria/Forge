package com.forge.creator5.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.forge.creator5.lan.Creator5Detail
import com.forge.creator5.lan.FilamentSlotInfo
import com.forge.creator5.lan.GcodeFileEntry

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrinterDashboardScreen(
    state: DashboardUiState,
    onIpChange: (String) -> Unit,
    onSerialChange: (String) -> Unit,
    onCheckCodeChange: (String) -> Unit,
    onDiscover: () -> Unit,
    onConnect: () -> Unit,
    onRefresh: () -> Unit,
    onCameraLightChange: (Boolean) -> Unit,
    onJobAction: (String) -> Unit,
    onClearPlatform: () -> Unit,
    onPreheat: (Int, Int, String) -> Unit,
    onCooldown: () -> Unit,
    onSetSpeed: (Int) -> Unit,
    onLoadPrinterFiles: () -> Unit,
    onPrintStoredFile: (String) -> Unit
) {
    val hasSavedParams = state.ip.isNotBlank() && state.serialNumber.isNotBlank() && state.checkCode.isNotBlank()
    var showConnectionForm by remember { mutableStateOf(!hasSavedParams) }
    var showPrinterFiles by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Forge", fontWeight = FontWeight.Bold)
                        Text(
                            text = if (state.isConnected) {
                                "${state.detail?.name ?: "Creator 5"} • ${state.ip}"
                            } else {
                                "FlashForge Creator 5 LAN Companion"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    if (state.isConnected) {
                        IconButton(onClick = onRefresh) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                        }
                    }
                    IconButton(onClick = { showConnectionForm = !showConnectionForm }) {
                        Icon(Icons.Default.Settings, contentDescription = "Printer connection settings")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (state.isUploading) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF172D45)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Sending ${state.uploadFileName ?: "file"} to Creator 5 (${(state.uploadProgress * 100).toInt()}%)",
                                color = Color(0xFF7DD3FC),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            LinearProgressIndicator(
                                progress = { state.uploadProgress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }

            state.errorMessage?.let { err ->
                item {
                    BannerCard(text = err, isError = true)
                }
            }
            state.statusBanner?.let { msg ->
                item {
                    BannerCard(text = msg, isError = false)
                }
            }

            if (showConnectionForm) {
                item {
                    ConnectionCard(
                        state = state,
                        onIpChange = onIpChange,
                        onSerialChange = onSerialChange,
                        onCheckCodeChange = onCheckCodeChange,
                        onDiscover = onDiscover,
                        onConnect = {
                            onConnect()
                            if (state.ip.isNotBlank() && state.serialNumber.isNotBlank() && state.checkCode.isNotBlank()) {
                                showConnectionForm = false
                            }
                        }
                    )
                }
            }

            state.detail?.let { detail ->
                item {
                    PrinterStatusCard(
                        detail = detail,
                        onJobAction = onJobAction,
                        onClearPlatform = onClearPlatform
                    )
                }
                if (detail.cameraStreamUrl.isNotBlank()) {
                    item {
                        LiveCameraCard(
                            streamUrl = detail.cameraStreamUrl,
                            isLightOn = detail.lightStatus.equals("open", ignoreCase = true),
                            onToggleLight = onCameraLightChange
                        )
                    }
                }
                item { ToolheadBarCard(detail) }
                item {
                    TempAndSpeedCard(
                        detail = detail,
                        onPreheat = onPreheat,
                        onCooldown = onCooldown,
                        onSetSpeed = onSetSpeed
                    )
                }

                // Toggleable On-Printer Files header (populates lazily on click to reveal)
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val next = !showPrinterFiles
                                showPrinterFiles = next
                                if (next) onLoadPrinterFiles()
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = if (state.gcodeFiles.isNotEmpty()) {
                                        "On-Printer Files (${state.gcodeFiles.size})"
                                    } else {
                                        "On-Printer Files"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (state.isLoadingFiles) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                }
                            }
                            Icon(
                                imageVector = if (showPrinterFiles) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (showPrinterFiles) "Collapse files" else "Expand files"
                            )
                        }
                    }
                }
            }

            if (showPrinterFiles && state.gcodeFiles.isNotEmpty()) {
                items(state.gcodeFiles, key = { it.gcodeFileName }) { entry ->
                    PrinterFileRow(
                        entry = entry,
                        thumbnail = state.thumbnails[entry.gcodeFileName],
                        onPrint = { onPrintStoredFile(entry.gcodeFileName) }
                    )
                }
            }
        }
    }
}

@Composable
private fun BannerCard(text: String, isError: Boolean) {
    val bg = if (isError) Color(0xFF3B1518) else Color(0xFF142A24)
    val fg = if (isError) Color(0xFFFCA5A5) else Color(0xFF6EE7B7)
    Card(
        colors = CardDefaults.cardColors(containerColor = bg),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(12.dp)
        )
    }
}

@Composable
private fun ConnectionCard(
    state: DashboardUiState,
    onIpChange: (String) -> Unit,
    onSerialChange: (String) -> Unit,
    onCheckCodeChange: (String) -> Unit,
    onDiscover: () -> Unit,
    onConnect: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("LAN Connection", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = onDiscover, enabled = !state.isDiscovering) {
                    if (state.isDiscovering) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text("Auto-Discover")
                }
            }

            OutlinedTextField(
                value = state.ip,
                onValueChange = onIpChange,
                label = { Text("Printer IP (e.g. 192.168.1.100)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = state.serialNumber,
                onValueChange = onSerialChange,
                label = { Text("Serial Number (e.g. SNMVLF...)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = state.checkCode,
                onValueChange = onCheckCodeChange,
                label = { Text("LAN CheckCode") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Button(
                onClick = onConnect,
                enabled = !state.isConnecting,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (state.isConnecting) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text("Connect to Creator 5")
            }
        }
    }
}

@Composable
private fun PrinterStatusCard(
    detail: Creator5Detail,
    onJobAction: (String) -> Unit,
    onClearPlatform: () -> Unit
) {
    val statusLower = detail.status.lowercase()
    val isPrinting = statusLower in setOf("printing", "building_from_sd", "heating", "calibrating", "busy")
    val isPaused = statusLower == "paused"
    val isCompleted = statusLower == "completed"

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
                    Text(detail.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "FW ${detail.firmwareVersion} • ${detail.measure} mm",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusChip(detail.status)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Bed: ${detail.platTemp.toInt()}° / ${detail.platTargetTemp.toInt()}°C")
                Text("Door: ${detail.doorStatus.ifBlank { "—" }}")
                Text("Free: ${"%.1f".format(detail.remainingDiskSpace)} GB")
            }

            if (detail.printFileName.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "Last / Active: ${detail.printFileName}",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (detail.targetPrintLayer > 0) {
                    Text(
                        text = "Layer ${detail.printLayer} / ${detail.targetPrintLayer} • ${(detail.printProgress * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }

            // Prominent Clear Platform banner button when print finished (unblocks 'Printer is busy')
            if (isCompleted) {
                Button(
                    onClick = onClearPlatform,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                ) {
                    Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Clear Platform (Ready for Next Print)")
                }
            }

            // Print & Platform Controls
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isPrinting) {
                    OutlinedButton(
                        onClick = { onJobAction("pause") },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Pause")
                    }
                } else if (isPaused) {
                    Button(
                        onClick = { onJobAction("continue") },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Resume")
                    }
                } else if (!isCompleted) {
                    OutlinedButton(
                        onClick = onClearPlatform,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Clear Plate")
                    }
                }

                OutlinedButton(
                    onClick = { onJobAction("cancel") },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Cancel Print")
                }
            }
        }
    }
}

@Composable
private fun StatusChip(status: String) {
    val (bg, fg) = when (status.lowercase()) {
        "ready", "idle" -> Color(0xFF143326) to Color(0xFF4ADE80)
        "printing", "building_from_sd" -> Color(0xFF172D45) to Color(0xFF38BDF8)
        "completed" -> Color(0xFF3B2A14) to Color(0xFFFBBF24)
        else -> Color(0xFF2B2F3A) to Color(0xFFD1D5DB)
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Text(
            text = status.uppercase(),
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun ToolheadBarCard(detail: Creator5Detail) {
    val slots = detail.matlStationInfo?.slotInfos.orEmpty()
    val temps = detail.nozzleTemps
    val targets = detail.nozzleTargetTemps

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "4-Toolhead Rack (T0–T3)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for (i in 0 until 4) {
                    val slot = slots.firstOrNull { it.slotId == i + 1 }
                    val temp = temps.getOrNull(i)?.toInt() ?: 0
                    val target = targets.getOrNull(i)?.toInt() ?: 0
                    ToolheadTile(
                        toolIndex = i,
                        slot = slot,
                        temp = temp,
                        target = target,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolheadTile(
    toolIndex: Int,
    slot: FilamentSlotInfo?,
    temp: Int,
    target: Int,
    modifier: Modifier = Modifier
) {
    val loaded = slot?.hasFilament == true
    val swatchColor = parseHexColor(slot?.materialColor)

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text("T$toolIndex", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (loaded) swatchColor else Color.Transparent)
                .border(1.5.dp, if (loaded) Color.White.copy(alpha = 0.6f) else Color.Gray, CircleShape)
        )
        Text(
            text = if (loaded) slot?.materialName?.ifBlank { "Loaded" } ?: "Loaded" else "Empty",
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            color = if (loaded) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = if (target > 0) "${temp}°/${target}°" else "${temp}°C",
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun TempAndSpeedCard(
    detail: Creator5Detail,
    onPreheat: (Int, Int, String) -> Unit,
    onCooldown: () -> Unit,
    onSetSpeed: (Int) -> Unit
) {
    val isPrinting = detail.status.lowercase() in setOf("printing", "building_from_sd")

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "Temperature & Speed",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { onPreheat(60, 210, "PLA") },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) {
                    Text("PLA 210°", fontSize = 11.sp, maxLines = 1)
                }
                OutlinedButton(
                    onClick = { onPreheat(75, 240, "PETG") },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) {
                    Text("PETG 240°", fontSize = 11.sp, maxLines = 1)
                }
                OutlinedButton(
                    onClick = onCooldown,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) {
                    Text("Cooldown", fontSize = 11.sp, maxLines = 1)
                }
            }

            if (isPrinting) {
                Text("Print Speed", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(50, 100, 125, 150).forEach { spd ->
                        FilterChip(
                            selected = false,
                            onClick = { onSetSpeed(spd) },
                            label = { Text("$spd%") }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PrinterFileRow(
    entry: GcodeFileEntry,
    thumbnail: Bitmap?,
    onPrint: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail.asImageBitmap(),
                    contentDescription = entry.gcodeFileName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF0A0C10))
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.gcodeFileName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val timeStr = formatDuration(entry.printingTime.toInt())
                val weightStr = if (entry.totalFilamentWeight > 0) "${"%.1f".format(entry.totalFilamentWeight)}g" else ""
                Text(
                    text = listOfNotNull(
                        timeStr.takeIf { it.isNotEmpty() },
                        weightStr.takeIf { it.isNotEmpty() },
                        "${entry.gcodeToolCnt}T"
                    ).joinToString(" • "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                entry.gcodeToolDatas.forEach { tool ->
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(parseHexColor(tool.materialColor))
                            .border(1.dp, Color.White.copy(alpha = 0.5f), CircleShape)
                    )
                }
                IconButton(onClick = onPrint) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = "Print ${entry.gcodeFileName}",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

private fun parseHexColor(hex: String?): Color {
    if (hex.isNullOrBlank()) return Color.Gray
    return runCatching {
        val clean = hex.removePrefix("#")
        val parsed = clean.toLong(16)
        when (clean.length) {
            6 -> Color(0xFF000000L or parsed)
            8 -> Color(parsed)
            else -> Color.Gray
        }
    }.getOrDefault(Color.Gray)
}

private fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return ""
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    return if (h > 0) "${h}h ${m}m" else "${m}m"
}

