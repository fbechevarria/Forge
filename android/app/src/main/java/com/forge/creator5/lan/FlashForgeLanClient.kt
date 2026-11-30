package com.forge.creator5.lan

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.InputStream
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * HTTP/1.1 client for FlashForge Creator 5 LAN API on port 8898.
 * Verified endpoints: /detail, /product, /gcodeList, /uploadGcode.
 */
class FlashForgeLanClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    private val httpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetMediaType = "application/octet-stream".toMediaType()

    suspend fun getDetail(creds: PrinterCredentials): Result<Creator5Detail> =
        withContext(Dispatchers.IO) {
            runCatching {
                val raw = postJson(creds, "/detail", AuthRequest(creds.serialNumber, creds.checkCode))
                val parsed = json.decodeFromString<DetailResponse>(raw)
                if (parsed.code != 0 || parsed.detail == null) {
                    error("Printer error (${parsed.code}): ${parsed.message}")
                }
                parsed.detail
            }
        }

    suspend fun getProduct(creds: PrinterCredentials): Result<ProductCapabilities> =
        withContext(Dispatchers.IO) {
            runCatching {
                val raw = postJson(creds, "/product", AuthRequest(creds.serialNumber, creds.checkCode))
                val parsed = json.decodeFromString<ProductResponse>(raw)
                if (parsed.code != 0 || parsed.product == null) {
                    error("Printer error (${parsed.code}): ${parsed.message}")
                }
                parsed.product
            }
        }

    suspend fun getGcodeList(creds: PrinterCredentials): Result<List<GcodeFileEntry>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val raw = postJson(creds, "/gcodeList", AuthRequest(creds.serialNumber, creds.checkCode))
                val parsed = json.decodeFromString<GcodeListResponse>(raw)
                if (parsed.code != 0) {
                    error("Printer error (${parsed.code}): ${parsed.message}")
                }
                if (parsed.gcodeListDetail.isNotEmpty()) {
                    parsed.gcodeListDetail
                } else {
                    parsed.gcodeList.map { GcodeFileEntry(gcodeFileName = it) }
                }
            }
        }

    suspend fun uploadGcode(
        creds: PrinterCredentials,
        fileName: String,
        fileSize: Long,
        openStream: () -> InputStream,
        printNow: Boolean,
        levelingBeforePrint: Boolean,
        materialMappings: List<MaterialMappingEntry> = emptyList(),
        gcodeToolCnt: Int = maxOf(1, materialMappings.size),
        onProgress: (Float) -> Unit
    ): Result<BasicApiResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val safeName = sanitizeFlashforgeFilename(fileName)
            val is3mf = safeName.lowercase().endsWith(".3mf")
            // Plain .gcode files MUST use useMatlStation=false & materialMappings=W10=
            // (verified live against Creator 5 :8898 — avoids crashing its 3MF metadata parser)
            val useMatlStation = is3mf && materialMappings.isNotEmpty()
            val materialMappingsB64 = if (useMatlStation) encodeMaterialMappingsB64(materialMappings) else "W10="

            // Build raw libcurl-exact multipart/form-data body WITHOUT OkHttp's extra per-part
            // Content-Length header, which crashes FlashForge's hand-rolled C HTTP parser on :8898.
            val boundary = "------------------------" + UUID.randomUUID().toString().replace("-", "").take(16)
            val preamble = (
                "--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"gcodeFile\"; filename=\"$safeName\"\r\n" +
                    "Content-Type: application/octet-stream\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
            val epilogue = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
            val totalContentLength = preamble.size.toLong() + fileSize + epilogue.size.toLong()
            val multipartMediaType = "multipart/form-data; boundary=$boundary".toMediaType()

            val rawMultipartBody = object : RequestBody() {
                override fun contentType() = multipartMediaType
                override fun contentLength() = totalContentLength
                override fun writeTo(sink: BufferedSink) {
                    sink.write(preamble)
                    openStream().use { input ->
                        val buf = ByteArray(32 * 1024)
                        var sent = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            sink.write(buf, 0, read)
                            sent += read
                            if (fileSize > 0) {
                                onProgress((sent.toFloat() / fileSize.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                    }
                    sink.write(epilogue)
                    sink.flush()
                }
            }

            // Exact Creator 5 :8898/uploadGcode headers per endpoints_creator5_1.9.2.yaml:
            // Only send materialMappings when printNow == true (otherwise mappings persist in firmware RAM).
            val reqBuilder = Request.Builder()
                .url("${creds.baseUrl}/uploadGcode")
                .header("Connection", "close")
                .header("serialNumber", creds.serialNumber)
                .header("checkCode", creds.checkCode)
                .header("fileSize", fileSize.toString())
                .header("printNow", printNow.toString())
                .header("levelingBeforePrint", levelingBeforePrint.toString())
                .header("flowCalibration", "false")
                .header("timeLapseVideo", "false")
            if (printNow && useMatlStation) {
                reqBuilder.header("materialMappings", materialMappingsB64)
            }
            val request = reqBuilder.post(rawMultipartBody).build()

            httpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    error("HTTP ${response.code}: $raw")
                }
                val parsed = json.decodeFromString<BasicApiResponse>(raw)
                if (parsed.code == 2) {
                    error("Printer is busy (code 2). Dismiss any 'Print Completed' dialog on the Creator 5 touchscreen and retry.")
                }
                if (parsed.code != 0) {
                    error("Upload rejected (code ${parsed.code}): ${parsed.message}")
                }
                parsed
            }
        }
    }

    suspend fun setLight(creds: PrinterCredentials, on: Boolean): Result<BasicApiResponse> =
        sendControl(creds, "lightControl_cmd", mapOf("status" to if (on) "open" else "close"))

    /** action: "pause", "continue", or "cancel" */
    suspend fun controlJob(creds: PrinterCredentials, action: String): Result<BasicApiResponse> =
        sendControl(creds, "jobCtl_cmd", mapOf("jobID" to "", "action" to action))

    /** Resets Creator 5 from 'completed' (busy) back to 'ready' after clearing the build plate. */
    suspend fun clearPlatform(creds: PrinterCredentials): Result<BasicApiResponse> =
        sendControl(creds, "stateCtrl_cmd", mapOf("action" to "setClearPlatform"))

    /**
     * Sets bed and per-toolhead temperatures using Creator 5's required 4-element nozzles[] array.
     * platform: -200 = ignore, -100 = off, >0 = target C.
     * nozzles: 4 elements [T0..T3], negative = ignore, 0 = off, >0 = target C.
     */
    suspend fun setTemperatures(
        creds: PrinterCredentials,
        platform: Int = -200,
        nozzles: List<Int> = listOf(-200, -200, -200, -200)
    ): Result<BasicApiResponse> = withContext(Dispatchers.IO) {
        runCatching {
            require(nozzles.size == 4) { "Creator 5 requires exactly 4 nozzle targets." }
            val req = TemperatureCtlRequest(
                serialNumber = creds.serialNumber,
                checkCode = creds.checkCode,
                payload = TemperatureCtlPayload(
                    args = TemperatureCtlArgs(platform = platform, nozzles = nozzles)
                )
            )
            val raw = postJson(creds, "/control", req)
            val parsed = json.decodeFromString<BasicApiResponse>(raw)
            if (parsed.code != 0) error("Temperature control failed (${parsed.code}): ${parsed.message}")
            parsed
        }
    }

    /** Adjusts live print speed % (sentinel -200 ignores all other fields). */
    suspend fun setPrintSpeed(
        creds: PrinterCredentials,
        speedPercent: Int
    ): Result<BasicApiResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = PrinterCtlRequest(
                serialNumber = creds.serialNumber,
                checkCode = creds.checkCode,
                payload = PrinterCtlPayload(
                    args = PrinterCtlArgs(speed = speedPercent.coerceIn(20, 200))
                )
            )
            val raw = postJson(creds, "/control", req)
            val parsed = json.decodeFromString<BasicApiResponse>(raw)
            if (parsed.code != 0) error("Speed control failed (${parsed.code}): ${parsed.message}")
            parsed
        }
    }

    /** Fetches Base64 PNG thumbnail bytes for a stored file via POST :8898/gcodeThumb. */
    suspend fun getGcodeThumbBytes(
        creds: PrinterCredentials,
        fileName: String
    ): Result<ByteArray?> = withContext(Dispatchers.IO) {
        runCatching {
            val req = GcodeThumbRequest(creds.serialNumber, creds.checkCode, fileName)
            val raw = postJson(creds, "/gcodeThumb", req)
            val parsed = json.decodeFromString<GcodeThumbResponse>(raw)
            if (parsed.code != 0 || parsed.imageData.isBlank()) return@runCatching null
            Base64.getDecoder().decode(parsed.imageData.trim())
        }
    }

    suspend fun printStoredFile(
        creds: PrinterCredentials,
        fileName: String,
        levelingBeforePrint: Boolean = false,
        useMatlStation: Boolean = false,
        gcodeToolCnt: Int = 1,
        materialMappings: List<MaterialMappingEntry> = emptyList()
    ): Result<BasicApiResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = PrintGcodeRequest(
                serialNumber = creds.serialNumber,
                checkCode = creds.checkCode,
                fileName = fileName,
                levelingBeforePrint = levelingBeforePrint,
                materialMappings = materialMappings
            )
            val raw = postJson(creds, "/printGcode", req)
            val parsed = json.decodeFromString<BasicApiResponse>(raw)
            if (parsed.code == 2) {
                error("Printer is busy (code 2). Dismiss any dialog on the Creator 5 touchscreen and retry.")
            }
            if (parsed.code != 0) {
                error("Print failed (code ${parsed.code}): ${parsed.message}")
            }
            parsed
        }
    }

    private suspend fun sendControl(
        creds: PrinterCredentials,
        cmd: String,
        args: Map<String, String>
    ): Result<BasicApiResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = ControlRequest(
                serialNumber = creds.serialNumber,
                checkCode = creds.checkCode,
                payload = ControlPayload(cmd = cmd, args = args)
            )
            val raw = postJson(creds, "/control", req)
            val parsed = json.decodeFromString<BasicApiResponse>(raw)
            if (parsed.code != 0) {
                error("Control '$cmd' failed (code ${parsed.code}): ${parsed.message}")
            }
            parsed
        }
    }

    private inline fun <reified T> postJson(creds: PrinterCredentials, path: String, payload: T): String {
        val body = json.encodeToString(payload).toRequestBody(jsonMediaType)
        val request = Request.Builder()
            .url("${creds.baseUrl}$path")
            .post(body)
            .build()

        httpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                error("HTTP ${response.code} on $path: $raw")
            }
            return raw
        }
    }

    companion object {
        private val COMPACT_JSON = Json { encodeDefaults = true }

        /** Encodes materialMappings as Base64 JSON matching OrcaSlicer ("W10=" when empty). */
        fun encodeMaterialMappingsB64(mappings: List<MaterialMappingEntry>): String {
            val jsonStr = if (mappings.isEmpty()) "[]" else COMPACT_JSON.encodeToString(mappings)
            return Base64.getEncoder().encodeToString(jsonStr.toByteArray(Charsets.UTF_8))
        }

        fun sanitizeFlashforgeFilename(name: String): String {
            val cleaned = name.replace(Regex("""[<>:\[\]/\\|?*"]"""), "_").trim()
            return cleaned.ifBlank { "print.gcode" }
        }
    }
}

