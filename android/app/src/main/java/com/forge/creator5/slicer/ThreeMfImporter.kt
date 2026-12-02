package com.forge.creator5.slicer

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory
import kotlin.math.sqrt

/**
 * Low-memory streaming .3mf importer using SAX with full support for:
 *  1. ZipFile-based reading (handles OrcaSlicer/Bambu .3mf files with STORED+EXT descriptors)
 *  2. 3MF <components> & <build><item> 3x4 affine transforms
 *  3. Bambu Studio / OrcaSlicer / Flash Studio metadata:
 *     - Metadata/project_settings.config (filament_colour hex palette)
 *     - Metadata/model_settings.config (object->part extruder 1..4 & name inheritance)
 *  4. Standard 3MF <basematerials> / <colorgroup> (pid + pindex hex colors)
 *  5. Exact Prusa/Orca/Bambu TriangleSelector paint_color decoding with watertight
 *     inward-thickened painted inlays so CuraEngine carves surface details cleanly.
 */
object ThreeMfImporter {

    fun import3mf(inputStream: InputStream, outputDir: File): List<MeshPart> {
        outputDir.mkdirs()
        val tmpZip = File(outputDir, "_src_${System.nanoTime()}.3mf")
        return try {
            FileOutputStream(tmpZip).use { out ->
                inputStream.copyTo(out, 64 * 1024)
            }
            import3mf(tmpZip, outputDir)
        } finally {
            tmpZip.delete()
        }
    }

    fun import3mf(file: File, outputDir: File): List<MeshPart> {
        outputDir.mkdirs()
        val rawParts = mutableListOf<RawExtractedPart>()
        val componentsByParent = mutableMapOf<String, MutableList<ComponentRef>>()
        val buildItems = mutableListOf<BuildItemRef>()
        var filamentPalette: List<String> = emptyList()
        var modelSettings = ModelSettingsMeta(emptyMap(), emptyMap())

        val saxFactory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
        }

        ZipFile(file).use { zip ->
            var partCounter = 0
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val rawEntryPath = normalizePath(entry.name)
                val lowerPath = rawEntryPath.lowercase()
                if (!entry.isDirectory) {
                    when {
                        lowerPath.endsWith("project_settings.config") -> {
                            val text = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
                            filamentPalette = parseFilamentColours(text)
                        }
                        lowerPath.endsWith("model_settings.config") -> {
                            val bytes = zip.getInputStream(entry).use { it.readBytes() }
                            modelSettings = parseModelSettings(bytes, saxFactory)
                        }
                        lowerPath.endsWith(".model") -> {
                            val handler = StreamingModelHandler(
                                modelPath = rawEntryPath,
                                outputDir = outputDir,
                                startPartIndex = partCounter,
                                onPartFinished = { raw ->
                                    rawParts.add(raw)
                                    partCounter++
                                },
                                onComponent = { parentKey, comp ->
                                    componentsByParent.getOrPut(parentKey) { mutableListOf() }.add(comp)
                                },
                                onBuildItem = { item ->
                                    buildItems.add(item)
                                }
                            )
                            zip.getInputStream(entry).buffered(64 * 1024).use { stream ->
                                saxFactory.newSAXParser().parse(stream, handler)
                            }
                        }
                    }
                }
            }
        }

        // Index extracted meshes by (normalizedModelPath, objectId)
        val rawByKey = rawParts.groupBy { "${it.modelPath}#${it.id}" }

        // Resolve <build><item> + recursive <components> affine transforms!
        val resolvedInstances = mutableListOf<Pair<RawExtractedPart, Affine3x4>>()
        if (buildItems.isNotEmpty()) {
            fun traverse(modelPath: String, objId: String, parentTransform: Affine3x4, depth: Int) {
                if (depth > 8) return
                val key = "$modelPath#$objId"
                rawByKey[key]?.forEach { raw ->
                    resolvedInstances.add(raw to parentTransform)
                }
                componentsByParent[key]?.forEach { comp ->
                    val targetPath = comp.targetPath ?: modelPath
                    val combined = multiplyAffine(parentTransform, comp.transform)
                    traverse(targetPath, comp.targetObjectId, combined, depth + 1)
                }
            }
            for (item in buildItems) {
                traverse(item.modelPath, item.objectId, item.transform, 0)
            }
        }

        // Fallback if a .3mf had no <build> items referencing meshes
        val finalPairs: List<Pair<RawExtractedPart, Affine3x4>> =
            if (resolvedInstances.isNotEmpty()) resolvedInstances
            else rawParts.map { it to IDENTITY_AFFINE }

        val placedDir = File(outputDir, "placed").apply { mkdirs() }
        val baseToolByKey = mutableMapOf<String, Int>()
        val result = ArrayList<MeshPart>(finalPairs.size)

        finalPairs.forEachIndexed { idx, (raw, worldTransform) ->
            if (raw.isNonModelType || raw.id in modelSettings.nonModelPartIds) {
                raw.stlFile.delete()
                return@forEachIndexed
            }

            val metaName = modelSettings.names[raw.id]?.takeIf { it.isNotBlank() }
            val displayName = if (raw.name.startsWith("Part_") && metaName != null) {
                val colorSuffix = Regex(""" \(Color \d+\)$""").find(raw.name)?.value.orEmpty()
                metaName + colorSuffix
            } else {
                raw.name
            }

            val metaExtruder1Based = raw.paintExtruder1Based
                ?: modelSettings.extruders[raw.id]
                ?: modelSettings.extruders[displayName]
                ?: modelSettings.extruders[raw.name]

            val toolhead = when {
                metaExtruder1Based != null && metaExtruder1Based >= 1 -> (metaExtruder1Based - 1) % 4
                raw.materialIndex != null -> raw.materialIndex % 4
                else -> idx % 4
            }

            val instanceKey = "${raw.modelPath}#${raw.id}"
            if (!raw.isPaintedInlay) {
                baseToolByKey[instanceKey] = toolhead
            } else if (baseToolByKey[instanceKey] == toolhead) {
                // Skip redundant painted inlay that matches its parent base mesh toolhead
                return@forEachIndexed
            }

            val (finalFile, finalBounds) = if (worldTransform.isIdentity()) {
                raw.stlFile to raw.bounds
            } else {
                val out = File(placedDir, "placed_${idx}_${raw.stlFile.name}")
                val newBounds = applyAffineToBinaryStl(raw.stlFile, out, worldTransform)
                out to newBounds
            }

            val paletteHex = when {
                metaExtruder1Based != null && metaExtruder1Based in 1..filamentPalette.size ->
                    filamentPalette[metaExtruder1Based - 1]
                toolhead in filamentPalette.indices && filamentPalette.isNotEmpty() ->
                    filamentPalette[toolhead]
                else -> null
            }

            result.add(
                MeshPart(
                    id = "${raw.id}_$idx",
                    name = displayName,
                    stlFile = finalFile,
                    triangleCount = raw.triangleCount,
                    bounds = finalBounds,
                    toolhead = toolhead,
                    sourceColorHex = normalizeHex(raw.materialHex ?: paletteHex),
                    isPaintedInlay = raw.isPaintedInlay,
                    sourcePaintExtruder = if (raw.isPaintedInlay) raw.paintExtruder1Based else null
                )
            )
        }
        return result
    }

    /**
     * 3MF 3x4 affine matrix in row-vector convention:
     * x' = m00*x + m10*y + m20*z + m30
     * y' = m01*x + m11*y + m21*z + m31
     * z' = m02*x + m12*y + m22*z + m32
     */
    private class Affine3x4(val m: FloatArray) {
        fun isIdentity(): Boolean {
            return m[0] == 1f && m[1] == 0f && m[2] == 0f &&
                m[3] == 0f && m[4] == 1f && m[5] == 0f &&
                m[6] == 0f && m[7] == 0f && m[8] == 1f &&
                m[9] == 0f && m[10] == 0f && m[11] == 0f
        }
    }

    private val IDENTITY_AFFINE = Affine3x4(
        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f)
    )

    private fun parseAffine(attr: String?): Affine3x4 {
        if (attr.isNullOrBlank()) return IDENTITY_AFFINE
        val parts = attr.trim().split(Regex("\\s+"))
        if (parts.size < 12) return IDENTITY_AFFINE
        val vals = FloatArray(12)
        for (i in 0 until 12) {
            vals[i] = parts[i].toFloatOrNull() ?: return IDENTITY_AFFINE
        }
        return Affine3x4(vals)
    }

    /** Compose parent (A) after child (B): apply B then A in 3MF row-vector convention (v * B * A). */
    private fun multiplyAffine(parent: Affine3x4, child: Affine3x4): Affine3x4 {
        if (parent.isIdentity()) return child
        if (child.isIdentity()) return parent
        val a = parent.m
        val b = child.m
        val r = FloatArray(12)
        // Rows 0..2 (3x3 linear part): B_3x3 * A_3x3
        for (row in 0..2) {
            for (col in 0..2) {
                r[row * 3 + col] =
                    b[row * 3 + 0] * a[0 + col] +
                    b[row * 3 + 1] * a[3 + col] +
                    b[row * 3 + 2] * a[6 + col]
            }
        }
        // Row 3 (translation): B_trans * A_3x3 + A_trans
        for (col in 0..2) {
            r[9 + col] =
                b[9] * a[0 + col] +
                b[10] * a[3 + col] +
                b[11] * a[6 + col] +
                a[9 + col]
        }
        return Affine3x4(r)
    }

    /** Streams a binary STL through a 3MF 3x4 affine transform in O(1) memory. */
    private fun applyAffineToBinaryStl(inFile: File, outFile: File, affine: Affine3x4): BoundingBox {
        val m = affine.m
        val len = inFile.length()
        if (len < 84) {
            inFile.copyTo(outFile, overwrite = true)
            return StlUtils.inspect(outFile).bounds
        }

        val header = ByteArray(84)
        FileInputStream(inFile).use { it.read(header) }
        val triCount = ByteBuffer.wrap(header, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int

        val inTri = ByteArray(50)
        val inBb = ByteBuffer.wrap(inTri).order(ByteOrder.LITTLE_ENDIAN)
        val outBb = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)

        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY; var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY

        fun xform(x: Float, y: Float, z: Float): Triple<Float, Float, Float> {
            val nx = m[0] * x + m[3] * y + m[6] * z + m[9]
            val ny = m[1] * x + m[4] * y + m[7] * z + m[10]
            val nz = m[2] * x + m[5] * y + m[8] * z + m[11]
            return Triple(nx, ny, nz)
        }

        BufferedInputStream(FileInputStream(inFile), 64 * 1024).use { input ->
            input.skip(84)
            BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                out.write(header)
                repeat(triCount) {
                    var offset = 0
                    while (offset < 50) {
                        val r = input.read(inTri, offset, 50 - offset)
                        if (r <= 0) break
                        offset += r
                    }
                    if (offset == 50) {
                        val (x1, y1, z1) = xform(inBb.getFloat(12), inBb.getFloat(16), inBb.getFloat(20))
                        val (x2, y2, z2) = xform(inBb.getFloat(24), inBb.getFloat(28), inBb.getFloat(32))
                        val (x3, y3, z3) = xform(inBb.getFloat(36), inBb.getFloat(40), inBb.getFloat(44))

                        val ux = x2 - x1; val uy = y2 - y1; val uz = z2 - z1
                        val vx = x3 - x1; val vy = y3 - y1; val vz = z3 - z1
                        val fnx = uy * vz - uz * vy
                        val fny = uz * vx - ux * vz
                        val fnz = ux * vy - uy * vx

                        outBb.clear()
                        outBb.putFloat(fnx); outBb.putFloat(fny); outBb.putFloat(fnz)
                        outBb.putFloat(x1); outBb.putFloat(y1); outBb.putFloat(z1)
                        outBb.putFloat(x2); outBb.putFloat(y2); outBb.putFloat(z2)
                        outBb.putFloat(x3); outBb.putFloat(y3); outBb.putFloat(z3)
                        outBb.putShort(0)
                        out.write(outBb.array())

                        for ((px, py, pz) in listOf(Triple(x1, y1, z1), Triple(x2, y2, z2), Triple(x3, y3, z3))) {
                            if (px < minX) minX = px; if (py < minY) minY = py; if (pz < minZ) minZ = pz
                            if (px > maxX) maxX = px; if (py > maxY) maxY = py; if (pz > maxZ) maxZ = pz
                        }
                    }
                }
            }
        }

        return if (minX.isFinite()) BoundingBox(minX, minY, minZ, maxX, maxY, maxZ)
        else BoundingBox(0f, 0f, 0f, 0f, 0f, 0f)
    }

    private fun normalizePath(path: String): String =
        path.replace('\\', '/').trimStart('/')

    internal fun parseFilamentColours(jsonText: String): List<String> {
        val arrayMatch = Regex(""""filament_colour"\s*:\s*\[([^\]]*)\]""").find(jsonText) ?: return emptyList()
        return Regex(""""(#[0-9A-Fa-f]{6,8})"""").findAll(arrayMatch.groupValues[1])
            .map { normalizeHex(it.groupValues[1]) ?: it.groupValues[1] }
            .toList()
    }

    private data class ModelSettingsMeta(
        val extruders: Map<String, Int>,
        val names: Map<String, String>,
        val nonModelPartIds: Set<String> = emptySet()
    )

    private fun parseModelSettings(xmlBytes: ByteArray, saxFactory: SAXParserFactory): ModelSettingsMeta {
        val extruders = mutableMapOf<String, Int>()
        val names = mutableMapOf<String, String>()
        val nonModelPartIds = mutableSetOf<String>()
        runCatching {
            val handler = object : DefaultHandler() {
                var currentObjectId: String? = null
                var currentObjectExtruder: Int? = null
                var currentObjectName: String? = null
                var currentPartId: String? = null
                var currentPartExtruder: Int? = null
                var currentPartName: String? = null

                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val tag = (qName ?: localName ?: "").substringAfter(':').lowercase()
                    when (tag) {
                        "object" -> {
                            currentObjectId = attributes?.getValue("id")
                            currentObjectExtruder = null
                            currentObjectName = null
                            currentPartId = null
                            currentPartExtruder = null
                            currentPartName = null
                        }
                        "part" -> {
                            currentPartId = attributes?.getValue("id")
                            currentPartExtruder = null
                            currentPartName = null
                            val subtype = attributes?.getValue("subtype")?.trim()?.lowercase()
                            if (!subtype.isNullOrBlank() && subtype != "normal_part") {
                                currentPartId?.let { nonModelPartIds.add(it) }
                            }
                        }
                        "metadata" -> {
                            val key = attributes?.getValue("key")?.lowercase()
                            val value = attributes?.getValue("value")
                            if (key == "name" && !value.isNullOrBlank()) {
                                if (currentPartId != null) {
                                    currentPartName = value
                                    names[currentPartId!!] = value
                                } else {
                                    currentObjectName = value
                                    currentObjectId?.let { names[it] = value }
                                }
                            } else if (key == "extruder" && !value.isNullOrBlank()) {
                                val ext = value.toIntOrNull()
                                if (ext != null && ext >= 1) {
                                    if (currentPartId != null) {
                                        currentPartExtruder = ext
                                        extruders[currentPartId!!] = ext
                                        currentPartName?.let { extruders[it] = ext }
                                    } else {
                                        currentObjectExtruder = ext
                                        currentObjectId?.let { extruders[it] = ext }
                                        currentObjectName?.let { extruders[it] = ext }
                                    }
                                }
                            }
                        }
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    val tag = (qName ?: localName ?: "").substringAfter(':').lowercase()
                    if (tag == "part") {
                        currentPartId?.let { partId ->
                            if (currentPartExtruder == null && currentObjectExtruder != null) {
                                extruders[partId] = currentObjectExtruder!!
                                (currentPartName ?: currentObjectName)?.let { extruders[it] = currentObjectExtruder!! }
                            }
                            if (currentPartName == null && currentObjectName != null) {
                                names[partId] = currentObjectName!!
                            }
                        }
                        currentPartId = null
                        currentPartExtruder = null
                        currentPartName = null
                    } else if (tag == "object") {
                        currentObjectId = null
                        currentObjectExtruder = null
                        currentObjectName = null
                    }
                }
            }
            saxFactory.newSAXParser().parse(xmlBytes.inputStream(), handler)
        }
        return ModelSettingsMeta(extruders, names, nonModelPartIds)
    }

    private fun normalizeHex(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val clean = raw.trim().removePrefix("#")
        return when (clean.length) {
            6 -> "#${clean.uppercase()}"
            8 -> "#${clean.substring(0, 6).uppercase()}"
            else -> null
        }
    }

    private data class ComponentRef(
        val targetPath: String?,
        val targetObjectId: String,
        val transform: Affine3x4
    )

    private data class BuildItemRef(
        val modelPath: String,
        val objectId: String,
        val transform: Affine3x4
    )

    private data class RawExtractedPart(
        val modelPath: String,
        val id: String,
        val name: String,
        val stlFile: File,
        val triangleCount: Int,
        val bounds: BoundingBox,
        val materialIndex: Int?,
        val materialHex: String?,
        val paintExtruder1Based: Int?,
        val isPaintedInlay: Boolean = false,
        val isNonModelType: Boolean = false
    )

    private class IntTriList(initialCapacity: Int = 256) {
        var data = IntArray(initialCapacity * 3)
        var size = 0 // number of ints (triCount * 3)

        fun addTriangle(v1: Int, v2: Int, v3: Int) {
            if (size + 3 > data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = v1
            data[size++] = v2
            data[size++] = v3
        }
    }

    private class StreamingStlWriter(
        val file: File,
        label: String
    ) {
        private val out = BufferedOutputStream(FileOutputStream(file), 32 * 1024)
        private val triBuf = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)
        var triCount = 0
            private set

        private var minX = Float.POSITIVE_INFINITY
        private var minY = Float.POSITIVE_INFINITY
        private var minZ = Float.POSITIVE_INFINITY
        private var maxX = Float.NEGATIVE_INFINITY
        private var maxY = Float.NEGATIVE_INFINITY
        private var maxZ = Float.NEGATIVE_INFINITY

        init {
            val header = ByteArray(80)
            val bytes = label.toByteArray(Charsets.US_ASCII)
            System.arraycopy(bytes, 0, header, 0, minOf(bytes.size, 80))
            out.write(header)
            out.write(ByteArray(4))
        }

        fun writeTriangle(
            x1: Float, y1: Float, z1: Float,
            x2: Float, y2: Float, z2: Float,
            x3: Float, y3: Float, z3: Float
        ) {
            val ux = x2 - x1; val uy = y2 - y1; val uz = z2 - z1
            val vx = x3 - x1; val vy = y3 - y1; val vz = z3 - z1
            val nx = uy * vz - uz * vy
            val ny = uz * vx - ux * vz
            val nz = ux * vy - uy * vx

            triBuf.clear()
            triBuf.putFloat(nx); triBuf.putFloat(ny); triBuf.putFloat(nz)
            triBuf.putFloat(x1); triBuf.putFloat(y1); triBuf.putFloat(z1)
            triBuf.putFloat(x2); triBuf.putFloat(y2); triBuf.putFloat(z2)
            triBuf.putFloat(x3); triBuf.putFloat(y3); triBuf.putFloat(z3)
            triBuf.putShort(0)
            out.write(triBuf.array())
            triCount++

            updateBounds(x1, y1, z1)
            updateBounds(x2, y2, z2)
            updateBounds(x3, y3, z3)
        }

        fun finish(): BoundingBox? {
            out.flush()
            out.close()
            if (triCount <= 0) {
                file.delete()
                return null
            }
            val countBytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(triCount).array()
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(80)
                raf.write(countBytes)
            }
            return if (minX.isFinite()) {
                BoundingBox(minX, minY, minZ, maxX, maxY, maxZ)
            } else {
                BoundingBox(0f, 0f, 0f, 0f, 0f, 0f)
            }
        }

        private fun updateBounds(x: Float, y: Float, z: Float) {
            if (x < minX) minX = x; if (y < minY) minY = y; if (z < minZ) minZ = z
            if (x > maxX) maxX = x; if (y > maxY) maxY = y; if (pzMax(z)) maxZ = z
        }

        private fun pzMax(z: Float): Boolean = z > maxZ
    }

    private class StreamingModelHandler(
        private val modelPath: String,
        private val outputDir: File,
        startPartIndex: Int,
        private val onPartFinished: (RawExtractedPart) -> Unit,
        private val onComponent: (String, ComponentRef) -> Unit,
        private val onBuildItem: (BuildItemRef) -> Unit
    ) : DefaultHandler() {

        private var partIndex = startPartIndex
        private val colorGroups = mutableMapOf<String, MutableList<String>>()
        private var activeGroupId: String? = null

        private var currentObjId = ""
        private var currentObjName = ""
        private var currentObjType: String? = null
        private var currentObjPid: String? = null
        private var currentObjPindex: Int? = null
        private var inMesh = false

        private var vertices = FloatArray(3072)
        private var vertexFloats = 0

        private var baseWriter: StreamingStlWriter? = null
        private var totalTriCount = 0
        private val paintedTrisByBucket = linkedMapOf<Int, IntTriList>()
        private var dominantTriPid: String? = null
        private var dominantTriPindex: Int? = null

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
            val tag = (qName ?: localName ?: "").substringAfter(':').lowercase()
            when (tag) {
                "basematerials", "colorgroup" -> {
                    activeGroupId = attributes?.getValue("id")
                    if (activeGroupId != null) {
                        colorGroups.getOrPut(activeGroupId!!) { mutableListOf() }
                    }
                }
                "base", "color" -> {
                    val gid = activeGroupId ?: return
                    val hex = attributes?.getValue("displaycolor") ?: attributes?.getValue("color")
                    if (!hex.isNullOrBlank()) {
                        colorGroups.getOrPut(gid) { mutableListOf() }.add(hex)
                    }
                }
                "object" -> {
                    currentObjId = attributes?.getValue("id")?.takeIf { it.isNotBlank() } ?: "${partIndex + 1}"
                    currentObjName = attributes?.getValue("name")?.takeIf { it.isNotBlank() } ?: "Part_${partIndex + 1}"
                    currentObjType = attributes?.getValue("type")?.trim()?.lowercase()
                    currentObjPid = attributes?.getValue("pid")
                    currentObjPindex = attributes?.getValue("pindex")?.toIntOrNull()
                }
                "component" -> if (attributes != null && currentObjId.isNotBlank()) {
                    val targetId = attributes.getValue("objectid") ?: return
                    // Production extension path attribute can be p:path or path
                    var targetPath: String? = null
                    for (i in 0 until attributes.length) {
                        val attrName = attributes.getQName(i).substringAfter(':').lowercase()
                        if (attrName == "path") {
                            targetPath = normalizePath(attributes.getValue(i))
                            break
                        }
                    }
                    val xform = parseAffine(attributes.getValue("transform"))
                    onComponent("$modelPath#$currentObjId", ComponentRef(targetPath, targetId, xform))
                }
                "item" -> if (attributes != null) {
                    val objId = attributes.getValue("objectid") ?: return
                    val xform = parseAffine(attributes.getValue("transform"))
                    onBuildItem(BuildItemRef(modelPath, objId, xform))
                }
                "mesh" -> {
                    inMesh = true
                    vertexFloats = 0
                    baseWriter = null
                    totalTriCount = 0
                    paintedTrisByBucket.clear()
                    dominantTriPid = null
                    dominantTriPindex = null
                }
                "vertex" -> if (inMesh && attributes != null) {
                    val x = attributes.getValue("x")?.toFloatOrNull() ?: 0f
                    val y = attributes.getValue("y")?.toFloatOrNull() ?: 0f
                    val z = attributes.getValue("z")?.toFloatOrNull() ?: 0f
                    if (vertexFloats + 3 > vertices.size) {
                        vertices = vertices.copyOf(vertices.size * 2)
                    }
                    vertices[vertexFloats++] = x
                    vertices[vertexFloats++] = y
                    vertices[vertexFloats++] = z
                }
                "triangle" -> if (inMesh && attributes != null) {
                    val v1 = attributes.getValue("v1")?.toIntOrNull() ?: return
                    val v2 = attributes.getValue("v2")?.toIntOrNull() ?: return
                    val v3 = attributes.getValue("v3")?.toIntOrNull() ?: return
                    val maxVertex = vertexFloats / 3
                    if (v1 !in 0 until maxVertex || v2 !in 0 until maxVertex || v3 !in 0 until maxVertex) return

                    if (dominantTriPid == null) {
                        attributes.getValue("pid")?.let { dominantTriPid = it }
                        attributes.getValue("p1")?.toIntOrNull()?.let { dominantTriPindex = it }
                    }

                    val paintAttr = attributes.getValue("paint_color")
                    val bucket = decodePaintColorExtruder(paintAttr)

                    val writer = baseWriter ?: run {
                        val safeName = currentObjName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        val file = File(outputDir, "${safeName}_${partIndex}.stl")
                        StreamingStlWriter(file, "Forge 3MF: $currentObjName").also { baseWriter = it }
                    }

                    writer.writeTriangle(
                        vertices[v1 * 3], vertices[v1 * 3 + 1], vertices[v1 * 3 + 2],
                        vertices[v2 * 3], vertices[v2 * 3 + 1], vertices[v2 * 3 + 2],
                        vertices[v3 * 3], vertices[v3 * 3 + 1], vertices[v3 * 3 + 2]
                    )
                    totalTriCount++

                    if (bucket > 0) {
                        paintedTrisByBucket.getOrPut(bucket) { IntTriList() }.addTriangle(v1, v2, v3)
                    }
                }
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val tag = (qName ?: localName ?: "").substringAfter(':').lowercase()
            if (tag == "basematerials" || tag == "colorgroup") {
                activeGroupId = null
            } else if (tag == "mesh" && inMesh) {
                inMesh = false
                val vertexCount = vertexFloats / 3

                val pid = currentObjPid ?: dominantTriPid
                val pindex = currentObjPindex ?: dominantTriPindex
                val matHex = pid?.let { colorGroups[it]?.getOrNull(pindex ?: 0) }

                val finishedBase = baseWriter
                baseWriter = null
                val baseBounds = finishedBase?.finish()

                val wholeMeshBucket = if (
                    paintedTrisByBucket.size == 1 &&
                    totalTriCount > 0 &&
                    paintedTrisByBucket.values.first().size / 3 == totalTriCount
                ) {
                    paintedTrisByBucket.keys.first()
                } else {
                    null
                }

                val nonModelType = currentObjType != null && currentObjType != "model"

                if (finishedBase != null && baseBounds != null) {
                    onPartFinished(
                        RawExtractedPart(
                            modelPath = modelPath,
                            id = currentObjId,
                            name = currentObjName,
                            stlFile = finishedBase.file,
                            triangleCount = finishedBase.triCount,
                            bounds = baseBounds,
                            materialIndex = pindex,
                            materialHex = matHex,
                            paintExtruder1Based = wholeMeshBucket,
                            isPaintedInlay = false,
                            isNonModelType = nonModelType
                        )
                    )
                    partIndex++
                }

                if (wholeMeshBucket == null && paintedTrisByBucket.isNotEmpty() && !nonModelType) {
                    val safeName = currentObjName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    for ((bucket, triList) in paintedTrisByBucket) {
                        if (triList.size < 3) continue
                        val inlayFile = File(outputDir, "${safeName}_${partIndex}_c$bucket.stl")
                        val (inlayBounds, inlayTris) = writeThickenedInlayStl(
                            vertices = vertices,
                            vertexCount = vertexCount,
                            triList = triList,
                            outFile = inlayFile,
                            label = "Forge 3MF Inlay: $currentObjName"
                        ) ?: continue

                        onPartFinished(
                            RawExtractedPart(
                                modelPath = modelPath,
                                id = currentObjId,
                                name = "$currentObjName (Color $bucket)",
                                stlFile = inlayFile,
                                triangleCount = inlayTris,
                                bounds = inlayBounds,
                                materialIndex = pindex,
                                materialHex = matHex,
                                paintExtruder1Based = bucket,
                                isPaintedInlay = true
                            )
                        )
                        partIndex++
                    }
                }

                paintedTrisByBucket.clear()
                if (vertices.size > 65536) {
                    vertices = FloatArray(3072)
                }
                vertexFloats = 0
            }
        }

        /**
         * Extrudes a painted surface patch inward along smoothed outward normals (-1.4 mm inward,
         * +0.02 mm outward) and stitches every boundary half-edge into a closed, watertight solid
         * slab so CuraEngine carves surface paint details cleanly without non-manifold warnings.
         */
        private fun writeThickenedInlayStl(
            vertices: FloatArray,
            vertexCount: Int,
            triList: IntTriList,
            outFile: File,
            label: String,
            outwardBias: Float = 0.02f,
            inwardDepth: Float = 1.4f
        ): Pair<BoundingBox, Int>? {
            if (vertexCount <= 0 || triList.size < 3) return null
            val normAccum = FloatArray(vertexCount * 3)
            val edgeSet = HashSet<Long>(triList.size * 2)

            var i = 0
            while (i + 2 < triList.size) {
                val a = triList.data[i]
                val b = triList.data[i + 1]
                val c = triList.data[i + 2]
                i += 3

                val ax = vertices[a * 3]; val ay = vertices[a * 3 + 1]; val az = vertices[a * 3 + 2]
                val bx = vertices[b * 3]; val by = vertices[b * 3 + 1]; val bz = vertices[b * 3 + 2]
                val cx = vertices[c * 3]; val cy = vertices[c * 3 + 1]; val cz = vertices[c * 3 + 2]

                val ux = bx - ax; val uy = by - ay; val uz = bz - az
                val vx = cx - ax; val vy = cy - ay; val vz = cz - az
                val nx = uy * vz - uz * vy
                val ny = uz * vx - ux * vz
                val nz = ux * vy - uy * vx

                normAccum[a * 3] += nx; normAccum[a * 3 + 1] += ny; normAccum[a * 3 + 2] += nz
                normAccum[b * 3] += nx; normAccum[b * 3 + 1] += ny; normAccum[b * 3 + 2] += nz
                normAccum[c * 3] += nx; normAccum[c * 3 + 1] += ny; normAccum[c * 3 + 2] += nz

                edgeSet.add(packEdge(a, b))
                edgeSet.add(packEdge(b, c))
                edgeSet.add(packEdge(c, a))
            }

            // Normalize accumulated normals per vertex
            for (v in 0 until vertexCount) {
                val nx = normAccum[v * 3]
                val ny = normAccum[v * 3 + 1]
                val nz = normAccum[v * 3 + 2]
                val len = sqrt(nx * nx + ny * ny + nz * nz)
                if (len > 1e-8f) {
                    normAccum[v * 3] = nx / len
                    normAccum[v * 3 + 1] = ny / len
                    normAccum[v * 3 + 2] = nz / len
                }
            }

            val writer = StreamingStlWriter(outFile, label)

            fun fx(v: Int) = vertices[v * 3] + outwardBias * normAccum[v * 3]
            fun fy(v: Int) = vertices[v * 3 + 1] + outwardBias * normAccum[v * 3 + 1]
            fun fz(v: Int) = vertices[v * 3 + 2] + outwardBias * normAccum[v * 3 + 2]
            fun bx(v: Int) = vertices[v * 3] - inwardDepth * normAccum[v * 3]
            fun by(v: Int) = vertices[v * 3 + 1] - inwardDepth * normAccum[v * 3 + 1]
            fun bz(v: Int) = vertices[v * 3 + 2] - inwardDepth * normAccum[v * 3 + 2]

            i = 0
            while (i + 2 < triList.size) {
                val a = triList.data[i]
                val b = triList.data[i + 1]
                val c = triList.data[i + 2]
                i += 3

                // Front face (CCW outward)
                writer.writeTriangle(fx(a), fy(a), fz(a), fx(b), fy(b), fz(b), fx(c), fy(c), fz(c))
                // Back face (reversed winding, facing inward)
                writer.writeTriangle(bx(a), by(a), bz(a), bx(c), by(c), bz(c), bx(b), by(b), bz(b))
            }

            // Stitch boundary rim walls for every naked directed edge (a -> b)
            for (packed in edgeSet) {
                val a = (packed ushr 32).toInt()
                val b = packed.toInt()
                if (!edgeSet.contains(packEdge(b, a))) {
                    writer.writeTriangle(fx(a), fy(a), fz(a), bx(a), by(a), bz(a), bx(b), by(b), bz(b))
                    writer.writeTriangle(fx(a), fy(a), fz(a), bx(b), by(b), bz(b), fx(b), fy(b), fz(b))
                }
            }

            val bounds = writer.finish() ?: return null
            return bounds to writer.triCount
        }

        private fun packEdge(a: Int, b: Int): Long =
            (a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL)

        /**
         * Exact PrusaSlicer / OrcaSlicer / Bambu Studio TriangleSelector nibble-tree deserializer.
         * Reads hex nibbles right-to-left, computes area weights for subdivided triangles, and
         * returns the dominant state (0 = base/unpainted, 1..15 = 1-based extruder).
         */
        private fun decodePaintColorExtruder(paintAttr: String?): Int {
            if (paintAttr.isNullOrBlank()) return 0
            val s = paintAttr.trim()
            val nibbles = IntArray(s.length)
            var len = 0
            for (k in s.length - 1 downTo 0) {
                val v = s[k].digitToIntOrNull(16) ?: return 0
                nibbles[len++] = v
            }
            if (len == 0) return 0

            val weights = FloatArray(16)
            var idx = 0

            fun parse(weight: Float) {
                if (idx >= len) return
                val n = nibbles[idx++]
                val splitSides = n and 0x3
                if (splitSides == 0) {
                    var state = (n ushr 2) and 0x3
                    if (state == 3 && idx < len) {
                        state = 3 + nibbles[idx++]
                    }
                    if (state in weights.indices) {
                        weights[state] += weight
                    }
                } else {
                    val children = splitSides + 1
                    val childW = weight / children
                    for (c in 0 until children) {
                        parse(childW)
                    }
                }
            }

            parse(1.0f)

            var bestState = 0
            var bestWeight = -1f
            for (st in weights.indices) {
                if (weights[st] > bestWeight) {
                    bestWeight = weights[st]
                    bestState = st
                }
            }
            return bestState
        }
    }
}
