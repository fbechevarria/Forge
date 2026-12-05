package com.forge.creator5.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

@Composable
fun LiveCameraCard(
    streamUrl: String,
    isLightOn: Boolean,
    onToggleLight: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var streaming by remember { mutableStateOf(false) }
    var currentFrame by remember { mutableStateOf<Bitmap?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(streaming, streamUrl) {
        if (!streaming || streamUrl.isBlank()) {
            currentFrame = null
            errorText = null
            return@LaunchedEffect
        }

        errorText = null
        withContext(Dispatchers.IO) {
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder().url(streamUrl).build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        errorText = "Camera HTTP ${response.code}"
                        return@withContext
                    }
                    val input = BufferedInputStream(response.body?.byteStream() ?: return@withContext, 32 * 1024)
                    val frameBuf = ByteArrayOutputStream(64 * 1024)

                    var prev = -1
                    var inFrame = false

                    while (isActive) {
                        val b = input.read()
                        if (b == -1) break

                        if (!inFrame) {
                            if (prev == 0xFF && b == 0xD8) {
                                frameBuf.reset()
                                frameBuf.write(0xFF)
                                frameBuf.write(0xD8)
                                inFrame = true
                            }
                        } else {
                            frameBuf.write(b)
                            if (prev == 0xFF && b == 0xD9) {
                                val bytes = frameBuf.toByteArray()
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                if (bmp != null) {
                                    currentFrame = bmp
                                }
                                inFrame = false
                            }
                        }
                        prev = b
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    errorText = "Stream disconnected: ${e.message ?: "check LAN"}"
                }
            }
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier.fillMaxWidth()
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
                Text(
                    "Live Camera",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val lightTint = if (isLightOn) Color(0xFFFBBF24) else MaterialTheme.colorScheme.onSurfaceVariant
                    OutlinedButton(
                        onClick = { onToggleLight(!isLightOn) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (isLightOn) Color(0xFF3B2F14) else Color.Transparent,
                            contentColor = lightTint
                        ),
                        border = if (isLightOn) {
                            BorderStroke(1.dp, Color(0xFFFBBF24).copy(alpha = 0.65f))
                        } else {
                            ButtonDefaults.outlinedButtonBorder(enabled = true)
                        }
                    ) {
                        Icon(
                            imageVector = if (isLightOn) Icons.Default.Lightbulb else Icons.Outlined.Lightbulb,
                            contentDescription = if (isLightOn) "Turn light off" else "Turn light on",
                            tint = lightTint,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    OutlinedButton(onClick = {
                        streaming = !streaming
                    }) {
                        Icon(
                            if (streaming) Icons.Default.VideocamOff else Icons.Default.Videocam,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (streaming) "Stop" else "View")
                    }
                }
            }

            if (streaming) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0A0C10)),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = currentFrame
                    when {
                        bmp != null -> {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "Creator 5 live camera",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        errorText != null -> {
                            Text(
                                text = errorText ?: "",
                                color = Color(0xFFFCA5A5),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                        else -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                                Text(
                                    "Connecting to camera...",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

