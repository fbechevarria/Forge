package com.forge.creator5.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

private const val URL_PRINTABLES = "https://www.printables.com/model"
private const val URL_MAKERWORLD = "https://makerworld.com/en"

private fun buildChromeLikeUserAgent(context: Context): String =
    runCatching {
        WebSettings.getDefaultUserAgent(context)
            .replace("; wv)", ")")
            .replace("Version/4.0 ", "")
    }.getOrDefault(
        "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
    )

private fun openInChrome(context: Context, url: String) {
    val uri = Uri.parse(url)
    val chromeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
        setPackage("com.android.chrome")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(chromeIntent)
    } catch (_: ActivityNotFoundException) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ModelBrowserScreen(
    isVisible: Boolean,
    initialUrl: String = URL_MAKERWORLD,
    saveToDownloads: Boolean = false,
    onClose: (() -> Unit)? = null,
    onModelDownloaded: (File) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedSite by remember { mutableIntStateOf(if (initialUrl.contains("makerworld", ignoreCase = true)) 1 else 0) }
    var pageProgress by remember { mutableIntStateOf(0) }
    var isDownloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableFloatStateOf(0f) }
    var downloadStatus by remember { mutableStateOf<String?>(null) }
    var downloadError by remember { mutableStateOf<String?>(null) }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val downloadDir = remember(saveToDownloads) {
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (saveToDownloads && publicDownloads != null && (publicDownloads.exists() || publicDownloads.mkdirs()) && publicDownloads.canWrite()) {
            publicDownloads
        } else {
            File(context.cacheDir, "forge_web_downloads").apply { mkdirs() }
        }
    }

    val httpClient = remember {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun startAuthenticatedDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        if (url.startsWith("blob:")) {
            // Pull blob bytes via JS bridge
            val safeName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val js = """
                (function() {
                  fetch('$url').then(r => r.blob()).then(b => {
                    var reader = new FileReader();
                    reader.onloadend = function() {
                      ForgeBlobBridge.onBlobData(reader.result, '$safeName');
                    };
                    reader.readAsDataURL(b);
                  });
                })();
            """.trimIndent()
            webViewRef?.evaluateJavascript(js, null)
            return
        }

        scope.launch {
            isDownloading = true
            downloadProgress = 0f
            downloadError = null
            val guessedName = resolveDownloadFileName(url, contentDisposition, mimeType)
            downloadStatus = "Downloading $guessedName..."
            // Read WebView.url on the Main thread before switching to Dispatchers.IO
            val refererUrl = webViewRef?.url
            val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: buildChromeLikeUserAgent(context)

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val cookies = CookieManager.getInstance().getCookie(url)
                    val reqBuilder = Request.Builder().url(url)
                    if (!cookies.isNullOrBlank()) reqBuilder.header("Cookie", cookies)
                    reqBuilder.header("User-Agent", effectiveUa)
                    if (!refererUrl.isNullOrBlank()) reqBuilder.header("Referer", refererUrl)

                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code})")
                        val body = resp.body ?: error("Empty response body")
                        val total = body.contentLength()
                        val headerDisp = resp.header("Content-Disposition") ?: contentDisposition
                        val finalName = resolveDownloadFileName(
                            resp.request.url.toString(),
                            headerDisp,
                            body.contentType()?.toString() ?: mimeType
                        )
                        val outFile = if (saveToDownloads) {
                            uniqueDownloadFile(downloadDir, finalName)
                        } else {
                            File(downloadDir, "${System.currentTimeMillis()}_$finalName")
                        }

                        body.byteStream().use { input ->
                            outFile.outputStream().use { output ->
                                val buf = ByteArray(32 * 1024)
                                var readTotal = 0L
                                while (true) {
                                    val r = input.read(buf)
                                    if (r <= 0) break
                                    output.write(buf, 0, r)
                                    readTotal += r
                                    if (total > 0) {
                                        val pct = (readTotal.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                        withContext(Dispatchers.Main) { downloadProgress = pct }
                                    }
                                }
                            }
                        }
                        outFile
                    }
                }
            }

            isDownloading = false
            result.onSuccess { file ->
                downloadStatus = "Imported ${file.name}!"
                onModelDownloaded(file)
            }.onFailure { err ->
                downloadError = err.message ?: "Download failed"
                downloadStatus = null
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Top site switcher & navigation bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = selectedSite == 0,
                    onClick = {
                        selectedSite = 0
                        webViewRef?.loadUrl(URL_PRINTABLES)
                    },
                    label = { Text("Printables", fontWeight = FontWeight.SemiBold) }
                )
                FilterChip(
                    selected = selectedSite == 1,
                    onClick = {
                        selectedSite = 1
                        webViewRef?.loadUrl(URL_MAKERWORLD)
                    },
                    label = { Text("MakerWorld", fontWeight = FontWeight.SemiBold) }
                )
            }

            Row {
                IconButton(onClick = { if (webViewRef?.canGoBack() == true) webViewRef?.goBack() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                IconButton(onClick = { if (webViewRef?.canGoForward() == true) webViewRef?.goForward() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Forward")
                }
                IconButton(onClick = { webViewRef?.reload() }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Reload")
                }
            }
        }

        if (pageProgress in 1..99) {
            LinearProgressIndicator(
                progress = { pageProgress / 100f },
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (isDownloading) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF142A24)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = downloadStatus ?: "Downloading model...",
                        color = Color(0xFF6EE7B7),
                        style = MaterialTheme.typography.labelMedium
                    )
                    if (downloadProgress > 0f) {
                        LinearProgressIndicator(progress = { downloadProgress }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }

        downloadError?.let { err ->
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF3B1518)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    text = err,
                    color = Color(0xFFFCA5A5),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            userAgentString = buildChromeLikeUserAgent(ctx)
                        }

                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                        addJavascriptInterface(
                            object {
                                @JavascriptInterface
                                fun onBlobData(dataUrl: String, fileName: String) {
                                    val base64Part = dataUrl.substringAfter(",", "")
                                    if (base64Part.isBlank()) return
                                    scope.launch(Dispatchers.IO) {
                                        val bytes = Base64.decode(base64Part, Base64.DEFAULT)
                                        val cleanName = sanitizeFileName(fileName)
                                        val outFile = if (saveToDownloads) {
                                            uniqueDownloadFile(downloadDir, cleanName)
                                        } else {
                                            File(downloadDir, "${System.currentTimeMillis()}_$cleanName")
                                        }
                                        outFile.writeBytes(bytes)
                                        withContext(Dispatchers.Main) {
                                            onModelDownloaded(outFile)
                                        }
                                    }
                                }
                            },
                            "ForgeBlobBridge"
                        )

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                pageProgress = newProgress
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                downloadError = null
                            }

                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val u = request?.url?.toString() ?: return false
                                val lower = u.lowercase().substringBefore('?')
                                if (lower.endsWith(".stl") || lower.endsWith(".3mf")) {
                                    startAuthenticatedDownload(u, settings.userAgentString, null, null)
                                    return true
                                }
                                return false
                            }
                        }

                        setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                            startAuthenticatedDownload(url, userAgent, contentDisposition, mimeType)
                        }

                        loadUrl(initialUrl)
                        webViewRef = this
                    }
                },
                update = { view ->
                    val targetVis = if (isVisible) View.VISIBLE else View.GONE
                    if (view.visibility != targetVis) {
                        view.visibility = targetVis
                    }
                }
            )
        }
    }
}

/**
 * Extracts the real filename from RFC 5987 (filename*=UTF-8''...) or standard
 * Content-Disposition headers and URL paths without letting Android's URLUtil
 * overwrite .3mf / .stl extensions with .bin on application/octet-stream responses.
 */
private fun resolveDownloadFileName(
    url: String,
    contentDisposition: String?,
    mimeType: String?
): String {
    if (!contentDisposition.isNullOrBlank()) {
        // 1. RFC 5987: filename*=UTF-8''example%20part.3mf
        val extMatch = Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')([^;\r\n]+)""").find(contentDisposition)
        if (extMatch != null) {
            val decoded = runCatching {
                java.net.URLDecoder.decode(extMatch.groupValues[1].trim().trim('"'), "UTF-8")
            }.getOrDefault(extMatch.groupValues[1])
            if (decoded.isNotBlank()) return sanitizeFileName(decoded)
        }
        // 2. Standard: filename="example.stl" or filename=example.3mf
        val stdMatch = Regex("""filename\s*=\s*"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE).find(contentDisposition)
        if (stdMatch != null) {
            val name = stdMatch.groupValues[1].trim()
            if (name.isNotBlank()) return sanitizeFileName(name)
        }
    }

    // 3. Extract from URL path if it explicitly ends with a known 3D extension
    val pathSegment = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
    val decodedPath = runCatching { java.net.URLDecoder.decode(pathSegment, "UTF-8") }.getOrDefault(pathSegment)
    val lowerPath = decodedPath.lowercase()
    if (lowerPath.endsWith(".3mf") || lowerPath.endsWith(".stl") || lowerPath.endsWith(".zip")) {
        return sanitizeFileName(decodedPath)
    }

    return sanitizeFileName(URLUtil.guessFileName(url, contentDisposition, mimeType))
}

private fun sanitizeFileName(raw: String): String {
    val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
    return cleaned.ifBlank { "model.3mf" }
}

private fun uniqueDownloadFile(dir: File, fileName: String): File {
    val sanitized = sanitizeFileName(fileName)
    val base = sanitized.substringBeforeLast('.', sanitized)
    val ext = sanitized.substringAfterLast('.', "")
    var candidate = File(dir, sanitized)
    var counter = 1
    while (candidate.exists()) {
        val nextName = if (ext.isNotBlank()) "${base}_$counter.$ext" else "${base}_$counter"
        candidate = File(dir, nextName)
        counter++
    }
    return candidate
}

