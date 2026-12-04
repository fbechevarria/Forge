package com.forge.creator5.slicer

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

@Serializable
data class SavedSliceRecord(
    val modelKey: String,
    val modelName: String,
    val modelPath: String? = null,
    val modelSizeBytes: Long = 0L,
    val gcodeFileName: String,
    val layerCount: Int,
    val estimatedTimeSeconds: Int,
    val filamentUsedMeters: Double,
    val usedToolheads: List<Int> = listOf(0),
    val toolColorsHex: Map<Int, String> = emptyMap(),
    val thumbnailFileName: String? = null,
    val slicedAtEpochMs: Long = System.currentTimeMillis()
)

data class SavedSliceMatch(
    val record: SavedSliceRecord,
    val gcodeFile: File,
    val thumbnailFile: File?
)

@Serializable
private data class SlicedModelIndex(
    val records: List<SavedSliceRecord> = emptyList()
)

/**
 * Persists the latest sliced G-code paired to each source model file so the Models tab
 * can show whether a model has been sliced before and re-print or re-slice it directly.
 */
class SlicedModelStore(context: Context) {

    private val libraryDir = File(context.filesDir, "sliced_library").apply { mkdirs() }
    private val indexFile = File(libraryDir, "index.json")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    @Synchronized
    fun saveSliceForModel(
        modelKey: String,
        modelName: String,
        modelPath: String?,
        modelSizeBytes: Long,
        sourceGcodeFile: File,
        sliceResult: SliceResult,
        usedToolheads: List<Int>,
        toolColorsHex: Map<Int, String>,
        previewData: GcodePreviewData? = null
    ): SavedSliceRecord {
        libraryDir.mkdirs()
        val keyHash = sha1Hex(modelKey).take(16)
        val safeBase = modelName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(36).ifBlank { "model" }
        val targetGcodeName = "${safeBase}_$keyHash.gcode"
        val targetGcodeFile = File(libraryDir, targetGcodeName)
        sourceGcodeFile.copyTo(targetGcodeFile, overwrite = true)

        val thumbName = "${safeBase}_$keyHash.png"
        val thumbFile = File(libraryDir, thumbName)
        val hasThumb = GcodeThumbnailRenderer.renderThumbnail(previewData, toolColorsHex, thumbFile)

        val current = loadIndex().records.toMutableList()
        val existingIdx = current.indexOfFirst {
            it.modelKey == modelKey ||
                (modelPath != null && it.modelPath == modelPath) ||
                (modelSizeBytes > 0L && it.modelName == modelName && it.modelSizeBytes == modelSizeBytes)
        }
        if (existingIdx >= 0) {
            val oldName = current[existingIdx].gcodeFileName
            if (oldName != targetGcodeName) {
                File(libraryDir, oldName).delete()
            }
            val oldThumb = current[existingIdx].thumbnailFileName
            if (oldThumb != null && oldThumb != thumbName) {
                File(libraryDir, oldThumb).delete()
            }
            current.removeAt(existingIdx)
        }

        val record = SavedSliceRecord(
            modelKey = modelKey,
            modelName = modelName,
            modelPath = modelPath,
            modelSizeBytes = modelSizeBytes,
            gcodeFileName = targetGcodeName,
            layerCount = sliceResult.layerCount,
            estimatedTimeSeconds = sliceResult.estimatedTimeSeconds,
            filamentUsedMeters = sliceResult.filamentUsedMeters,
            usedToolheads = usedToolheads.ifEmpty { listOf(0) },
            toolColorsHex = toolColorsHex,
            thumbnailFileName = if (hasThumb) thumbName else null,
            slicedAtEpochMs = System.currentTimeMillis()
        )
        current.add(0, record)
        saveIndex(SlicedModelIndex(current))
        return record
    }

    @Synchronized
    fun findSliceForModel(file: File): SavedSliceMatch? {
        val records = loadIndex().records
        val pathMatch = records.firstOrNull { it.modelPath == file.absolutePath }
            ?: records.firstOrNull {
                it.modelName == file.name && it.modelSizeBytes == file.length()
            }
            ?: return null
        val gcodeFile = File(libraryDir, pathMatch.gcodeFileName)
        if (!gcodeFile.exists() || gcodeFile.length() == 0L) return null
        val thumbFile = pathMatch.thumbnailFileName?.let { File(libraryDir, it) }?.takeIf { it.exists() && it.length() > 0L }
        return SavedSliceMatch(pathMatch, gcodeFile, thumbFile)
    }

    @Synchronized
    fun deleteSliceForModel(file: File) {
        val current = loadIndex().records.toMutableList()
        val iterator = current.iterator()
        var changed = false
        while (iterator.hasNext()) {
            val rec = iterator.next()
            val matches = rec.modelPath == file.absolutePath ||
                (rec.modelName == file.name && rec.modelSizeBytes == file.length())
            if (matches) {
                File(libraryDir, rec.gcodeFileName).delete()
                rec.thumbnailFileName?.let { File(libraryDir, it).delete() }
                iterator.remove()
                changed = true
            }
        }
        if (changed) {
            saveIndex(SlicedModelIndex(current))
        }
    }

    @Synchronized
    fun allValidRecords(): Map<String, Pair<SavedSliceRecord, File>> {
        val map = linkedMapOf<String, Pair<SavedSliceRecord, File>>()
        for (rec in loadIndex().records) {
            val gcodeFile = File(libraryDir, rec.gcodeFileName)
            if (gcodeFile.exists() && gcodeFile.length() > 0L) {
                map[rec.modelKey] = rec to gcodeFile
            }
        }
        return map
    }

    private fun loadIndex(): SlicedModelIndex {
        if (!indexFile.exists()) return SlicedModelIndex()
        return runCatching {
            json.decodeFromString<SlicedModelIndex>(indexFile.readText())
        }.getOrElse { SlicedModelIndex() }
    }

    private fun saveIndex(index: SlicedModelIndex) {
        indexFile.writeText(json.encodeToString(index))
    }

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
