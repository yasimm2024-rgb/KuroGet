package com.kuroget.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.webkit.WebViewAssetLoader
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    companion object {
        private const val REMOTE_RULES_URL =
            "https://raw.githubusercontent.com/yasimm2024-rgb/KuroGet/main/rules.json"
        private const val DEFAULT_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val AUTO_UPDATE_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val FAIL_UPDATE_COOLDOWN_MS = 30L * 60L * 1000L
    }

    private var webView: WebView? = null
    private var engineReady = false
    private var engineInitError: String? = null
    private var pendingSharedText: String? = null
    private var lastDetectedClipboard: String? = null

    private val updateMutex = Mutex()
    private val activeDownloads = AtomicInteger(0)

    private val errorHandler = CoroutineExceptionHandler { _, throwable ->
        engineInitError = "${throwable.javaClass.simpleName}: ${throwable.message}"
        Log.e("KuroGet", "Background error", throwable)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errorHandler)
    private val prefs by lazy { getSharedPreferences("kuroget_prefs", Context.MODE_PRIVATE) }
    private val downloadMeta = ConcurrentHashMap<String, DownloadTask>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val pausedIds = ConcurrentHashMap.newKeySet<String>()

    data class DownloadTask(
        val id: String,
        val url: String,
        val format: String,
        val title: String,
        val thumbnail: String,
        val mediaType: String,
        val customFilename: String = ""
    )

    data class SniffResult(
        val mediaUrl: String,
        val referer: String,
        val userAgent: String,
        val cookie: String,
        val pageTitle: String = "",
        val thumbnail: String = ""
    )

    data class SavedMedia(
        val path: String,
        val toastText: String
    )

    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = delegate.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val count = delegate.read(b, off, toRead)
            if (count > 0) remaining -= count
            return count
        }

        override fun close() {
            delegate.close()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0B0C10")
        window.navigationBarColor = Color.parseColor("#0B0C10")

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 101)
            }
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0C10"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return try {
                        val url = request.url
                        if (url.host == "appassets.androidplatform.net" && url.path == "/kuro-media") {
                            val target = url.getQueryParameter("uri")
                            if (!target.isNullOrBlank()) {
                                return serveLocalMediaResponse(target, request.requestHeaders ?: emptyMap())
                            }
                        }
                        assetLoader.shouldInterceptRequest(url)
                    } catch (_: Throwable) {
                        null
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pendingSharedText?.let {
                        sendSharedUrlToJs(it)
                        pendingSharedText = null
                    }
                    checkClipboardForUrl()
                }
            }
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }

        webView = wv
        setContentView(wv)
        wv.loadUrl("https://appassets.androidplatform.net/index.html")

        handleIncomingIntent(intent)
        initEngineAndRemoteRules()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) checkClipboardForUrl()
    }

    private fun showToast(msg: String) {
        runOnUiThread {
            try {
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildPlayableMediaUrl(savedPath: String): String {
        return "https://appassets.androidplatform.net/kuro-media?uri=${Uri.encode(savedPath)}"
    }

    private fun serveLocalMediaResponse(
        rawUri: String,
        requestHeaders: Map<String, String>
    ): WebResourceResponse? {
        return try {
            val stream: FileInputStream
            val totalLen: Long
            val mime: String

            if (rawUri.startsWith("content://")) {
                val uri = Uri.parse(rawUri)
                mime = contentResolver.getType(uri) ?: "audio/mpeg"
                val afd = contentResolver.openAssetFileDescriptor(uri, "r") ?: return null
                totalLen = if (afd.length >= 0) afd.length else afd.parcelFileDescriptor.statSize
                stream = afd.createInputStream()
            } else {
                val cleanPath = if (rawUri.startsWith("file://")) {
                    Uri.parse(rawUri).path ?: rawUri.removePrefix("file://")
                } else {
                    rawUri
                }
                val file = File(cleanPath)
                if (!file.exists() || !file.canRead()) return null
                val ext = file.extension.lowercase(Locale.US)
                mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "audio/mpeg"
                totalLen = file.length()
                stream = FileInputStream(file)
            }

            val rangeHeader = requestHeaders.entries
                .firstOrNull { it.key.equals("Range", ignoreCase = true) }
                ?.value

            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
                val parts = rangeHeader.removePrefix("bytes=").substringBefore(",").split("-")
                val start = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L
                val end = parts.getOrNull(1)?.trim()?.toLongOrNull()
                    ?.coerceAtMost(totalLen - 1) ?: (totalLen - 1)
                if (start in 0..end && end < totalLen) {
                    try {
                        stream.channel.position(start)
                    } catch (_: Throwable) {
                        var toSkip = start
                        while (toSkip > 0) {
                            val skipped = stream.skip(toSkip)
                            if (skipped <= 0) break
                            toSkip -= skipped
                        }
                    }
                    val contentLen = end - start + 1
                    val headers = mapOf(
                        "Accept-Ranges" to "bytes",
                        "Content-Range" to "bytes $start-$end/$totalLen",
                        "Content-Length" to contentLen.toString(),
                        "Access-Control-Allow-Origin" to "*"
                    )
                    return WebResourceResponse(
                        mime,
                        null,
                        206,
                        "Partial Content",
                        headers,
                        BoundedInputStream(stream, contentLen)
                    )
                }
            }

            val headers = mutableMapOf(
                "Accept-Ranges" to "bytes",
                "Access-Control-Allow-Origin" to "*"
            )
            if (totalLen > 0) headers["Content-Length"] = totalLen.toString()
            WebResourceResponse(mime, null, 200, "OK", headers, stream)
        } catch (t: Throwable) {
            Log.e("KuroGet", "Local media stream failed", t)
            null
        }
    }

    private fun extractCleanError(raw: String?): String {
        if (raw.isNullOrBlank()) return "Download failed"
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val errorLine = lines.lastOrNull { it.startsWith("ERROR:", ignoreCase = true) }
        if (errorLine != null) return errorLine.take(180)
        val nonWarning = lines.lastOrNull { !it.startsWith("WARNING:", ignoreCase = true) }
        return (nonWarning ?: lines.last()).take(180)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        try {
            if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                val wv = webView
                if (wv != null && wv.progress == 100) {
                    sendSharedUrlToJs(shared)
                } else {
                    pendingSharedText = shared
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun sendSharedUrlToJs(rawText: String) {
        callJs("window.KuroBridge && window.KuroBridge.onSharedUrlReceived(${JSONObject.quote(rawText)})")
    }

    private fun checkClipboardForUrl() {
        val text = readClipboard()
        if (text.contains("http://") || text.contains("https://")) {
            if (text != lastDetectedClipboard) {
                lastDetectedClipboard = text
                callJs("window.KuroBridge && window.KuroBridge.onClipboardDetected(${JSONObject.quote(text)})")
            }
        }
    }

    private fun readClipboard(): String {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
            val clip = cm.primaryClip ?: return ""
            if (clip.itemCount == 0) return ""
            clip.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    // =========================================================================
    // ENGINE INIT, SILENT BACKGROUND AUTO-UPDATE & OPTIONAL GLOBAL rules.json
    // =========================================================================
    private fun initEngineAndRemoteRules() {
        scope.launch {
            delay(400)
            refreshRemoteRulesIfNeeded(force = false)
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
                engineInitError = null

                val autoUpdate = prefs.getBoolean("auto_update", true)
                val lastCheck = prefs.getLong("last_update_ms", 0L)
                val elapsed = System.currentTimeMillis() - lastCheck
                if (autoUpdate && (lastCheck == 0L || elapsed >= AUTO_UPDATE_INTERVAL_MS)) {
                    runEngineUpdate(notifyUi = false)
                }
            } catch (t: Throwable) {
                engineInitError = "${t.javaClass.simpleName}: ${t.message}"
                Log.e("KuroGet", "Engine init failed", t)
            }
        }
    }

    private fun refreshRemoteRulesIfNeeded(force: Boolean) {
        val lastFetch = prefs.getLong("rules_fetch_ms", 0L)
        val elapsed = System.currentTimeMillis() - lastFetch
        if (!force && lastFetch != 0L && elapsed < 2L * 60L * 60L * 1000L) return
        try {
            val conn = (URL(REMOTE_RULES_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("User-Agent", "KuroGet/1.0")
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(body)
                prefs.edit()
                    .putString("remote_rules_json", body)
                    .putLong("rules_fetch_ms", System.currentTimeMillis())
                    .apply()
            }
            conn.disconnect()
        } catch (_: Throwable) {
        }
    }

    private fun getCachedRules(): JSONObject? {
        val raw = prefs.getString("remote_rules_json", null) ?: return null
        return try {
            JSONObject(raw)
        } catch (_: Throwable) {
            null
        }
    }

    private fun addArgsFromJsonArray(request: YoutubeDLRequest, arr: JSONArray?) {
        if (arr == null) return
        var i = 0
        while (i < arr.length()) {
            val token = arr.optString(i).trim()
            if (token.isEmpty()) {
                i++
                continue
            }
            val next = if (i + 1 < arr.length()) arr.optString(i + 1).trim() else ""
            if (token.startsWith("-") && next.isNotEmpty() && !next.startsWith("-")) {
                request.addOption(token, next)
                i += 2
            } else {
                request.addOption(token)
                i++
            }
        }
    }

    private fun applyRemoteRules(request: YoutubeDLRequest, url: String, useFallback: Boolean) {
        val lower = url.lowercase(Locale.US)
        val rules = getCachedRules()

        if (rules != null) {
            addArgsFromJsonArray(request, rules.optJSONArray("globalArgs"))
            val sites = rules.optJSONArray("sites")
            if (sites != null) {
                for (i in 0 until sites.length()) {
                    val site = sites.optJSONObject(i) ?: continue
                    val matches = site.optJSONArray("match") ?: continue
                    var matched = false
                    for (j in 0 until matches.length()) {
                        val m = matches.optString(j).lowercase(Locale.US)
                        if (m.isNotEmpty() && lower.contains(m)) {
                            matched = true
                            break
                        }
                    }
                    if (matched) {
                        addArgsFromJsonArray(request, site.optJSONArray("args"))
                        if (useFallback) {
                            addArgsFromJsonArray(request, site.optJSONArray("fallbackArgs"))
                        }
                    }
                }
            }
        } else {
            if (useFallback && isYouTubeUrl(url)) {
                request.addOption("--extractor-args", "youtube:player_client=android_vr,android,ios")
            }
            if (lower.contains("snapchat.com") || lower.contains("pinterest.com") || lower.contains("pin.it")) {
                request.addOption("--user-agent", DESKTOP_CHROME_UA)
            }
        }
    }

    private suspend fun runEngineUpdate(notifyUi: Boolean): Boolean {
        return updateMutex.withLock {
            var updated = false
            var lastErr = "Update failed"
            val channels = listOf(YoutubeDL.UpdateChannel.NIGHTLY, YoutubeDL.UpdateChannel.STABLE)
            for (channel in channels) {
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(applicationContext, channel)
                    updated = true
                    break
                } catch (t: Throwable) {
                    lastErr = extractCleanError(t.message)
                    Log.e("KuroGet", "Engine update failed on $channel", t)
                }
            }
            val now = System.currentTimeMillis()
            if (updated) {
                prefs.edit().putLong("last_update_ms", now).apply()
                val version = try {
                    YoutubeDL.getInstance().version(applicationContext)
                } catch (_: Throwable) {
                    null
                } ?: "Updated"
                if (notifyUi) {
                    showToast("Engine updated: $version")
                    callJs("window.KuroBridge && window.KuroBridge.onEngineUpdateResult(true, ${JSONObject.quote(version)}, ${JSONObject.quote(formatIso(now))})")
                }
            } else if (notifyUi) {
                showToast("Update failed")
                callJs("window.KuroBridge && window.KuroBridge.onEngineUpdateResult(false, ${JSONObject.quote(lastErr)}, ${JSONObject.quote(formatIso(now))})")
            }
            updated
        }
    }

    private fun isOnWifi(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isYouTubeUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.contains("youtube.com") || lower.contains("youtu.be")
    }

    private fun isSnapchatUrl(url: String): Boolean {
        return url.lowercase(Locale.US).contains("snapchat.com")
    }

    private fun isDirectDownloadUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        if (lower.contains("sc-cdn.net/d/")) return true
        val path = lower.substringBefore("?").substringBefore("#")
        val directExts = listOf(
            ".mp4", ".m4v", ".mov", ".webm", ".mkv",
            ".mp3", ".m4a", ".wav", ".ogg", ".flac", ".aac",
            ".jpg", ".jpeg", ".png", ".webp", ".gif",
            ".pdf", ".zip"
        )
        return directExts.any { path.endsWith(it) }
    }

    private fun isStreamPlaylistUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        val path = lower.substringBefore("?").substringBefore("#")
        return path.endsWith(".m3u8") || path.endsWith(".mpd") || lower.contains(".m3u8?")
    }

    private fun isGenericPlaceholderTitle(title: String): Boolean {
        val t = title.trim()
        return t.isEmpty() ||
            t.equals("Media", ignoreCase = true) ||
            t.startsWith("Loading ", ignoreCase = true) ||
            t.endsWith(" media", ignoreCase = true)
    }

    private fun inferMediaTypeFromExt(ext: String, fallback: String): String {
        return when (ext.lowercase(Locale.US)) {
            "mp3", "m4a", "wav", "ogg", "flac", "aac" -> "audio"
            "jpg", "jpeg", "png", "webp", "gif" -> "image"
            "mp4", "m4v", "mov", "webm", "mkv" -> "video"
            else -> fallback
        }
    }

    private fun cleanDisplayTitle(rawName: String): String {
        val decoded = try {
            URLDecoder.decode(rawName, "UTF-8")
        } catch (_: Throwable) {
            rawName
        }
        return decoded
            .substringBeforeLast(".")
            .replace(Regex("_[a-zA-Z0-9_-]{8,15}$"), "")
            .replace(Regex("[_]+"), " ")
            .trim()
            .ifBlank { "Saved Media" }
            .take(80)
    }

    private fun unescapeHtmlUrl(raw: String): String {
        return raw
            .replace("\\u002F", "/")
            .replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .trim()
    }

    private fun resolveRedirectUrl(startUrl: String, userAgent: String = DESKTOP_CHROME_UA): String {
        var current = startUrl
        try {
            var hops = 0
            while (hops < 6) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 10000
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                }
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (code in 300..399 && !loc.isNullOrBlank()) {
                    current = URL(URL(current), loc).toString()
                    hops++
                } else {
                    break
                }
            }
        } catch (_: Throwable) {
        }
        return current
    }

    private fun extractSnapchatDirectMedia(rawUrl: String): SniffResult? {
        val finalUrl = resolveRedirectUrl(rawUrl, DESKTOP_CHROME_UA)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 12000
                readTimeout = 15000
                setRequestProperty("User-Agent", DESKTOP_CHROME_UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            if (conn.responseCode !in 200..299) return null
            val html = conn.inputStream.bufferedReader().use { it.readText() }

            val title = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.trim()
                ?: Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.get(1)?.trim().orEmpty()

            val thumb = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.let { unescapeHtmlUrl(it) }.orEmpty()

            val patterns = listOf(
                Regex(""""contentUrl"\s*:\s*"(https?:[^"]+)""""),
                Regex(""""mediaUrl"\s*:\s*"(https?:[^"]+sc-cdn\.net[^"]+)""""),
                Regex(""""videoUrl"\s*:\s*"(https?:[^"]+)""""),
                Regex("""<meta[^>]+property=["']og:video(?::secure_url)?["'][^>]+content=["'](https?:[^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""https?://(?:cf-st|bolt-gcdn)\.sc-cdn\.net/d/[A-Za-z0-9_.-]+(?:\?[^"'\\\s<]+)?""")
            )

            for (regex in patterns) {
                val m = regex.find(html) ?: continue
                val candidate = unescapeHtmlUrl(if (m.groupValues.size > 1) m.groupValues[1] else m.value)
                if (candidate.startsWith("http") &&
                    !candidate.contains(".jpg", ignoreCase = true) &&
                    !candidate.contains(".jpeg", ignoreCase = true) &&
                    !candidate.contains(".png", ignoreCase = true) &&
                    !candidate.contains(".webp", ignoreCase = true)
                ) {
                    return SniffResult(
                        mediaUrl = candidate,
                        referer = finalUrl,
                        userAgent = DESKTOP_CHROME_UA,
                        cookie = "",
                        pageTitle = title.replace(" | Snapchat", "").trim(),
                        thumbnail = thumb
                    )
                }
            }
        } catch (_: Throwable) {
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun pushMetaUpdate(
        id: String,
        title: String? = null,
        thumbnail: String? = null,
        duration: String? = null,
        platform: String? = null,
        mediaType: String? = null
    ) {
        val json = JSONObject().apply {
            if (!title.isNullOrBlank()) put("title", title)
            if (!thumbnail.isNullOrBlank()) put("thumbnail", thumbnail)
            if (!duration.isNullOrBlank()) put("duration", duration)
            if (!platform.isNullOrBlank()) put("platform", platform)
            if (!mediaType.isNullOrBlank()) put("mediaType", mediaType)
        }
        if (json.length() > 0) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadMetaUpdate(${JSONObject.quote(id)}, ${JSONObject.quote(json.toString())})")
        }
    }

    private fun tryReadAndPushInfoJson(taskId: String, tempDir: File): String? {
        return try {
            val infoFile = tempDir.listFiles()?.firstOrNull {
                it.isFile && it.name.endsWith(".info.json") && it.length() > 20
            } ?: return null
            val obj = JSONObject(infoFile.readText())
            val title = obj.optString("title").trim().takeIf { it.isNotBlank() }
            val thumb = obj.optString("thumbnail").trim().takeIf { it.isNotBlank() }
            val durSec = obj.optDouble("duration", 0.0).toInt()
            val durStr = formatDuration(durSec)
            val platform = obj.optString("extractor").trim().takeIf { it.isNotBlank() }
            pushMetaUpdate(
                id = taskId,
                title = title,
                thumbnail = thumb,
                duration = durStr,
                platform = platform
            )
            title
        } catch (_: Throwable) {
            null
        }
    }

    private fun callJs(script: String) {
        runOnUiThread {
            try {
                webView?.evaluateJavascript(script, null)
            } catch (_: Throwable) {
            }
        }
    }

    private fun formatIso(ms: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(ms))
    }

    private fun formatDuration(totalSecs: Int): String {
        if (totalSecs <= 0) return ""
        val hrs = totalSecs / 3600
        val mins = (totalSecs % 3600) / 60
        val secs = totalSecs % 60
        return if (hrs > 0) String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        else String.format(Locale.US, "%d:%02d", mins, secs)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb)
        else String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }

    // =========================================================================
    // DIRECT GALLERY & MUSIC SAVER (Movies/KuroGet, Pictures/KuroGet, Music/KuroGet)
    // =========================================================================
    private fun saveToPublicMedia(sourceFile: File, preferredName: String): SavedMedia {
        val ext = sourceFile.extension.lowercase(Locale.US).ifBlank { "mp4" }
        val kind = inferMediaTypeFromExt(ext, "other")
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (kind) {
            "video" -> "video/mp4"
            "audio" -> "audio/mpeg"
            "image" -> "image/jpeg"
            else -> "application/octet-stream"
        }

        val usePreferred = preferredName.isNotBlank() &&
            !preferredName.startsWith("Loading_", ignoreCase = true) &&
            !preferredName.endsWith("_media.$ext", ignoreCase = true)

        val displayName = if (usePreferred) {
            val base = preferredName.substringBeforeLast(".").replace(Regex("[^a-zA-Z0-9._-]"), "_").take(60)
            if (base.isNotBlank()) "$base.$ext" else sourceFile.name
        } else {
            sourceFile.name
        }

        val toastText = when (kind) {
            "video" -> "Saved to Gallery (Movies/KuroGet)"
            "image" -> "Saved to Gallery (Pictures/KuroGet)"
            "audio" -> "Saved to Music/KuroGet"
            else -> "Saved to Downloads/KuroGet"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collectionUri = when (kind) {
                "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            }
            val relativePath = when (kind) {
                "video" -> Environment.DIRECTORY_MOVIES + "/KuroGet"
                "image" -> Environment.DIRECTORY_PICTURES + "/KuroGet"
                "audio" -> Environment.DIRECTORY_MUSIC + "/KuroGet"
                else -> Environment.DIRECTORY_DOWNLOADS + "/KuroGet"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (kind == "audio") {
                    put(MediaStore.Audio.Media.IS_MUSIC, 1)
                }
            }
            val resolver = contentResolver
            val uri = resolver.insert(collectionUri, values)
                ?: return SavedMedia(sourceFile.absolutePath, toastText)
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            sourceFile.delete()
            return SavedMedia(uri.toString(), toastText)
        } else {
            val baseDirType = when (kind) {
                "video" -> Environment.DIRECTORY_MOVIES
                "image" -> Environment.DIRECTORY_PICTURES
                "audio" -> Environment.DIRECTORY_MUSIC
                else -> Environment.DIRECTORY_DOWNLOADS
            }
            val dir = File(
                Environment.getExternalStoragePublicDirectory(baseDirType),
                "KuroGet"
            )
            if (!dir.exists()) dir.mkdirs()
            val dest = File(dir, displayName)
            sourceFile.copyTo(dest, overwrite = true)
            sourceFile.delete()
            MediaScannerConnection.scanFile(
                applicationContext,
                arrayOf(dest.absolutePath),
                arrayOf(mime),
                null
            )
            return SavedMedia(dest.absolutePath, toastText)
        }
    }

    // =========================================================================
    // LAYER 1: INSTANT DIRECT HTTP DOWNLOADER
    // =========================================================================
    private fun downloadDirectHttp(
        task: DownloadTask,
        targetUrl: String,
        headers: Map<String, String>,
        tempDir: File
    ): File? {
        var currentUrl = targetUrl
        var conn: HttpURLConnection? = null
        try {
            var hops = 0
            while (hops < 6) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20000
                    readTimeout = 25000
                    setRequestProperty("User-Agent", headers["User-Agent"] ?: DEFAULT_MOBILE_UA)
                    headers["Referer"]?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Referer", it) }
                    headers["Cookie"]?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    hops++
                } else {
                    break
                }
            }

            val activeConn = conn ?: return null
            if (activeConn.responseCode !in 200..299) return null

            val contentType = activeConn.contentType?.lowercase(Locale.US).orEmpty()
            if (contentType.startsWith("text/html")) return null

            val disposition = activeConn.getHeaderField("Content-Disposition").orEmpty()
            val dispName = Regex("""filename\*?=(?:UTF-8''|")?([^";]+)""", RegexOption.IGNORE_CASE)
                .find(disposition)?.groupValues?.get(1)?.trim()

            val urlFileName = currentUrl.substringBefore("?").substringBefore("#").substringAfterLast("/")
            val mimeExt = MimeTypeMap.getSingleton()
                .getExtensionFromMimeType(contentType.substringBefore(";").trim())
            var fileName = (dispName?.takeIf { it.isNotBlank() } ?: urlFileName)
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .take(70)
            if (fileName.isBlank() || !fileName.contains(".")) {
                val ext = mimeExt ?: "mp4"
                fileName = "kuroget_${System.currentTimeMillis()}.$ext"
            }

            val ext = fileName.substringAfterLast(".", "mp4")
            val resolvedTitle = if (isGenericPlaceholderTitle(task.title)) cleanDisplayTitle(fileName) else task.title
            pushMetaUpdate(
                id = task.id,
                title = resolvedTitle,
                mediaType = inferMediaTypeFromExt(ext, task.mediaType)
            )

            val outFile = File(tempDir, fileName)
            val totalBytes = activeConn.contentLengthLong
            var downloaded = 0L
            var lastUiMs = 0L
            var lastBytes = 0L

            activeConn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(16384)
                    while (true) {
                        if (cancelledIds.contains(task.id) || pausedIds.contains(task.id)) {
                            outFile.delete()
                            return null
                        }
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 350) {
                            val dtSec = ((now - lastUiMs).coerceAtLeast(1)) / 1000.0
                            val bps = (downloaded - lastBytes) / dtSec
                            val speed = when {
                                bps >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB/s", bps / (1024.0 * 1024.0))
                                bps >= 1024 -> String.format(Locale.US, "%.0f KB/s", bps / 1024.0)
                                else -> ""
                            }
                            val pct = if (totalBytes > 0) {
                                ((downloaded * 100.0) / totalBytes).coerceIn(2.0, 99.0)
                            } else {
                                ((downloaded / (1024.0 * 1024.0)) * 5.0).coerceIn(5.0, 92.0)
                            }
                            val pctStr = String.format(Locale.US, "%.1f", pct)
                            callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, $pctStr, ${JSONObject.quote(speed)}, 'Downloading...')")
                            lastUiMs = now
                            lastBytes = downloaded
                        }
                    }
                }
            }
            return if (outFile.exists() && outFile.length() > 0) outFile else null
        } catch (_: Throwable) {
            return null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    // =========================================================================
    // LAYER 3: HIDDEN AUTO-SNIFFER FALLBACK (INVISIBLE WEBVIEW)
    // =========================================================================
    private fun isSniffableMediaUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val blocked = listOf(
            "doubleclick", "googlesyndication", "google-analytics", "googletagmanager",
            "adservice", "/ads/", "favicon", "sprite", ".ts?", ".m4s", "pixel.", "analytics"
        )
        if (blocked.any { lower.contains(it) }) return false
        if (lower.contains("sc-cdn.net/d/")) return true
        val path = lower.substringBefore("?").substringBefore("#")
        val exts = listOf(".mp4", ".m3u8", ".mpd", ".webm", ".m4v", ".mov", ".mp3", ".m4a")
        if (exts.any { path.endsWith(it) }) return true
        if (lower.contains("mime_type=video") || lower.contains("mime=video") ||
            lower.contains(".mp4?") || lower.contains(".m3u8?")
        ) {
            return true
        }
        return false
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffMediaUrlFromPage(pageUrl: String): SniffResult? {
        val deferred = CompletableDeferred<SniffResult?>()
        var snifferWv: WebView? = null
        val ua = DEFAULT_MOBILE_UA

        try {
            withContext(Dispatchers.Main) {
                val wv = WebView(this@MainActivity).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.userAgentString = ua
                    settings.blockNetworkImage = true
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest
                        ): WebResourceResponse? {
                            val reqUrl = request.url?.toString().orEmpty()
                            if (!deferred.isCompleted && isSniffableMediaUrl(reqUrl)) {
                                val cookie = try {
                                    CookieManager.getInstance().getCookie(pageUrl).orEmpty()
                                } catch (_: Throwable) {
                                    ""
                                }
                                deferred.complete(SniffResult(reqUrl, pageUrl, ua, cookie))
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            if (deferred.isCompleted || view == null) return
                            val probeJs = """
                                (function(){
                                  try {
                                    var v = document.querySelector('video[src], video source[src], audio[src], audio source[src]');
                                    var src = v ? (v.currentSrc || v.src || v.getAttribute('src') || '') : '';
                                    if (!src) {
                                      var ogv = document.querySelector('meta[property="og:video:secure_url"], meta[property="og:video"], meta[name="twitter:player:stream"]');
                                      if (ogv) src = ogv.getAttribute('content') || '';
                                    }
                                    if (!src) {
                                      var nd = document.getElementById('__NEXT_DATA__');
                                      if (nd && nd.textContent) {
                                        var m = nd.textContent.match(/https?:\/\/(?:cf-st|bolt-gcdn)\.sc-cdn\.net\/d\/[^"\\]+/);
                                        if (m) src = m[0];
                                      }
                                    }
                                    var ogi = document.querySelector('meta[property="og:image"]');
                                    var img = ogi ? (ogi.getAttribute('content') || '') : '';
                                    var title = (document.title || '').trim();
                                    return JSON.stringify({ src: src, title: title, img: img });
                                  } catch(e) { return ''; }
                                })();
                            """.trimIndent()
                            view.evaluateJavascript(probeJs) { raw ->
                                if (deferred.isCompleted || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                                try {
                                    val unquoted = JSONObject("{\"v\":$raw}").optString("v")
                                    if (unquoted.isBlank()) return@evaluateJavascript
                                    val obj = JSONObject(unquoted)
                                    val src = obj.optString("src").trim()
                                    if (src.startsWith("http://") || src.startsWith("https://")) {
                                        val cookie = try {
                                            CookieManager.getInstance().getCookie(pageUrl).orEmpty()
                                        } catch (_: Throwable) {
                                            ""
                                        }
                                        deferred.complete(
                                            SniffResult(
                                                mediaUrl = src,
                                                referer = pageUrl,
                                                userAgent = ua,
                                                cookie = cookie,
                                                pageTitle = obj.optString("title"),
                                                thumbnail = obj.optString("img")
                                            )
                                        )
                                    }
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                }
                snifferWv = wv
                wv.loadUrl(pageUrl)
            }
            return withTimeoutOrNull(9000L) { deferred.await() }
        } catch (_: Throwable) {
            return null
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                try {
                    snifferWv?.stopLoading()
                    snifferWv?.webViewClient = WebViewClient()
                    snifferWv?.loadUrl("about:blank")
                    snifferWv?.destroy()
                } catch (_: Throwable) {
                }
            }
        }
    }

    // =========================================================================
    // MASTER 4-STEP DOWNLOAD PIPELINE
    // =========================================================================
    private suspend fun executeDownload(
        task: DownloadTask,
        allowAutoRetry: Boolean,
        isResume: Boolean = false,
        useFallbackClient: Boolean = false,
        allowSniffer: Boolean = true,
        overrideUrl: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        if (prefs.getBoolean("wifi_only", false) && !isOnWifi()) {
            val err = "Wi-Fi Only mode is enabled in Settings."
            showToast(err)
            callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote(err)}, false)")
            return
        }

        var targetUrl = overrideUrl ?: task.url
        val safeId = task.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val baseWork = getExternalFilesDir(null) ?: cacheDir
        val tempDir = File(baseWork, "dl_$safeId")
        if (!isResume && tempDir.exists()) tempDir.deleteRecursively()
        if (!tempDir.exists()) tempDir.mkdirs()

        if (overrideUrl == null && isSnapchatUrl(targetUrl)) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 2, '', 'Resolving Snapchat...')")
            val expanded = resolveRedirectUrl(targetUrl, DESKTOP_CHROME_UA)
            if (expanded.startsWith("http")) targetUrl = expanded
        }

        // --- LAYER 1: Direct File Link ---
        if (isDirectDownloadUrl(targetUrl)) {
            activeDownloads.incrementAndGet()
            try {
                callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 2, '', 'Connecting...')")
                val directFile = downloadDirectHttp(task, targetUrl, extraHeaders, tempDir)
                if (pausedIds.contains(task.id) || cancelledIds.remove(task.id)) {
                    tempDir.deleteRecursively()
                    return
                }
                if (directFile != null && directFile.exists()) {
                    val sizeText = formatSize(directFile.length())
                    val realTitle = if (isGenericPlaceholderTitle(task.title)) cleanDisplayTitle(directFile.name) else task.title
                    val saved = saveToPublicMedia(directFile, task.customFilename)
                    val playableUrl = buildPlayableMediaUrl(saved.path)
                    tempDir.deleteRecursively()
                    callJs("window.KuroBridge && window.KuroBridge.onDownloadComplete(${JSONObject.quote(task.id)}, ${JSONObject.quote(saved.path)}, ${JSONObject.quote(sizeText)}, ${JSONObject.quote(playableUrl)}, ${JSONObject.quote(realTitle)})")
                    showToast(saved.toastText)
                    return
                }
            } finally {
                if (activeDownloads.get() > 0) activeDownloads.decrementAndGet()
            }
        }

        // --- LAYER 2: Pure yt-dlp + Optional Remote rules.json ---
        var waitInit = 0
        while (!engineReady && engineInitError == null && waitInit < 40) {
            delay(300)
            waitInit++
        }
        if (!engineReady) {
            val err = engineInitError ?: "Engine not ready yet."
            showToast(err)
            callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote(err)}, false)")
            return
        }

        if (updateMutex.isLocked) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 1, '', 'Preparing...')")
            updateMutex.withLock { }
        }

        activeDownloads.incrementAndGet()
        val request = YoutubeDLRequest(targetUrl)
        val fmt = task.format.lowercase(Locale.US)
        val isAudioReq = fmt.contains("audio") || fmt.contains("mp3")
        when {
            isAudioReq -> {
                request.addOption("-f", "bestaudio/best")
                request.addOption("-x")
                request.addOption("--audio-format", "mp3")
                request.addOption("--audio-quality", "0")
            }
            fmt.contains("1080") -> {
                request.addOption("-f", "bestvideo[height<=1080][ext=mp4]+bestaudio[ext=m4a]/best[height<=1080][ext=mp4]/bestvideo[height<=1080]+bestaudio/best[height<=1080]/best")
                request.addOption("--merge-output-format", "mp4")
            }
            fmt.contains("720") -> {
                request.addOption("-f", "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[height<=720][ext=mp4]/bestvideo[height<=720]+bestaudio/best[height<=720]/best")
                request.addOption("--merge-output-format", "mp4")
            }
            else -> {
                request.addOption("-f", "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/bestvideo+bestaudio/best")
                request.addOption("--merge-output-format", "mp4")
            }
        }

        applyRemoteRules(request, targetUrl, useFallbackClient)
        extraHeaders["Referer"]?.takeIf { it.isNotBlank() }?.let { request.addOption("--referer", it) }
        extraHeaders["User-Agent"]?.takeIf { it.isNotBlank() }?.let { request.addOption("--user-agent", it) }
        extraHeaders["Cookie"]?.takeIf { it.isNotBlank() }?.let { request.addOption("--add-header", "Cookie:$it") }

        request.addOption("--write-info-json")
        request.addOption("--force-ipv4")
        request.addOption("--no-warnings")
        request.addOption("--no-playlist")
        request.addOption("--continue")
        request.addOption("--newline")
        request.addOption("--restrict-filenames")
        request.addOption("--no-mtime")
        request.addOption("--socket-timeout", "25")
        request.addOption("--retries", "2")
        request.addOption("-o", File(tempDir, "%(title).55s_%(id)s.%(ext)s").absolutePath)

        callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 2, '', 'Connecting...')")

        var shouldRetryEngine = false
        var shouldTrySniffer = false
        var finalErrorMsg = ""
        var metaPushed = false
        var extractedTitle: String? = null

        try {
            YoutubeDL.getInstance().execute(request, task.id) { progress, eta, line ->
                if (!metaPushed) {
                    val found = tryReadAndPushInfoJson(task.id, tempDir)
                    if (found != null) {
                        extractedTitle = found
                        metaPushed = true
                    }
                }
                val pct = if (progress.isNaN() || progress < 0f) 2f else progress.coerceIn(2f, 99f)
                val pctStr = String.format(Locale.US, "%.1f", pct)
                val speed = Regex("""([0-9.]+[KMG]i?B/s)""").find(line)?.groupValues?.get(1) ?: ""
                val status = when {
                    line.contains("ExtractAudio", ignoreCase = true) -> "Converting to MP3..."
                    line.contains("Merger", ignoreCase = true) || line.contains("ffmpeg", ignoreCase = true) -> "Merging..."
                    progress < 0f -> "Preparing..."
                    eta > 0 -> "ETA ${eta}s"
                    else -> "Downloading..."
                }
                callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, $pctStr, ${JSONObject.quote(speed)}, ${JSONObject.quote(status)})")
            }

            if (pausedIds.contains(task.id)) return
            if (cancelledIds.remove(task.id)) {
                tempDir.deleteRecursively()
                return
            }

            if (!metaPushed) {
                extractedTitle = tryReadAndPushInfoJson(task.id, tempDir)
            }

            val candidates = tempDir.listFiles()
                ?.filter {
                    it.isFile &&
                        !it.name.endsWith(".info.json") &&
                        !it.name.endsWith(".part") &&
                        !it.name.endsWith(".ytdl") &&
                        !it.name.endsWith(".tmp")
                }.orEmpty()

            val outputFile = if (isAudioReq) {
                candidates.firstOrNull { it.extension.equals("mp3", ignoreCase = true) }
                    ?: candidates.maxByOrNull { it.length() }
            } else {
                candidates.maxByOrNull { it.length() }
            }

            if (outputFile != null && outputFile.exists()) {
                callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 100, '', 'Saving...')")
                val sizeText = formatSize(outputFile.length())
                val realTitle = extractedTitle
                    ?: if (isGenericPlaceholderTitle(task.title)) cleanDisplayTitle(outputFile.name) else task.title
                val saved = saveToPublicMedia(outputFile, task.customFilename)
                val playableUrl = buildPlayableMediaUrl(saved.path)
                tempDir.deleteRecursively()
                callJs("window.KuroBridge && window.KuroBridge.onDownloadComplete(${JSONObject.quote(task.id)}, ${JSONObject.quote(saved.path)}, ${JSONObject.quote(sizeText)}, ${JSONObject.quote(playableUrl)}, ${JSONObject.quote(realTitle)})")
                showToast(saved.toastText)
                return
            } else {
                tempDir.deleteRecursively()
                finalErrorMsg = "Downloaded file not found."
            }
        } catch (t: Throwable) {
            if (pausedIds.contains(task.id)) return
            tempDir.deleteRecursively()
            if (cancelledIds.remove(task.id)) return

            finalErrorMsg = extractCleanError(t.message)
            if (allowAutoRetry) {
                shouldRetryEngine = true
            } else if (allowSniffer && !isYouTubeUrl(targetUrl)) {
                shouldTrySniffer = true
            }
        } finally {
            if (activeDownloads.get() > 0) activeDownloads.decrementAndGet()
        }

        // Fast Snapchat Direct Fallback
        if (isSnapchatUrl(targetUrl) && allowSniffer) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 3, '', 'Extracting Snapchat...')")
            val snapMedia = extractSnapchatDirectMedia(targetUrl)
            if (snapMedia != null && snapMedia.mediaUrl.isNotBlank()) {
                if (snapMedia.pageTitle.isNotBlank() || snapMedia.thumbnail.isNotBlank()) {
                    pushMetaUpdate(
                        id = task.id,
                        title = snapMedia.pageTitle.takeIf { it.isNotBlank() },
                        thumbnail = snapMedia.thumbnail.takeIf { it.isNotBlank() },
                        platform = "Snapchat"
                    )
                }
                val snapHeaders = mapOf(
                    "Referer" to snapMedia.referer,
                    "User-Agent" to snapMedia.userAgent
                )
                activeDownloads.incrementAndGet()
                val snapDir = File(baseWork, "dl_snap_$safeId")
                if (snapDir.exists()) snapDir.deleteRecursively()
                snapDir.mkdirs()
                try {
                    val file = downloadDirectHttp(task, snapMedia.mediaUrl, snapHeaders, snapDir)
                    if (file != null && file.exists()) {
                        val sizeText = formatSize(file.length())
                        val realTitle = snapMedia.pageTitle.takeIf { it.isNotBlank() } ?: "Snapchat Video"
                        val saved = saveToPublicMedia(file, task.customFilename)
                        val playableUrl = buildPlayableMediaUrl(saved.path)
                        snapDir.deleteRecursively()
                        callJs("window.KuroBridge && window.KuroBridge.onDownloadComplete(${JSONObject.quote(task.id)}, ${JSONObject.quote(saved.path)}, ${JSONObject.quote(sizeText)}, ${JSONObject.quote(playableUrl)}, ${JSONObject.quote(realTitle)})")
                        showToast(saved.toastText)
                        return
                    }
                } finally {
                    snapDir.deleteRecursively()
                    if (activeDownloads.get() > 0) activeDownloads.decrementAndGet()
                }
            }
        }

        // Instant Auto-Heal Retry (30-min silent update cooldown)
        if (shouldRetryEngine) {
            val lastCheck = prefs.getLong("last_update_ms", 0L)
            val elapsed = System.currentTimeMillis() - lastCheck
            callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 2, '', 'Retrying...')")
            if (prefs.getBoolean("auto_update", true) && (lastCheck == 0L || elapsed >= FAIL_UPDATE_COOLDOWN_MS)) {
                refreshRemoteRulesIfNeeded(force = true)
                runEngineUpdate(notifyUi = false)
            }
            executeDownload(
                task = task,
                allowAutoRetry = false,
                isResume = false,
                useFallbackClient = true,
                allowSniffer = allowSniffer
            )
            return
        }

        // --- LAYER 3: Hidden Auto-Sniffer Fallback ---
        if (shouldTrySniffer) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 3, '', 'Deep scanning page...')")
            val sniffed = sniffMediaUrlFromPage(targetUrl)
            if (sniffed != null && sniffed.mediaUrl.isNotBlank()) {
                if (sniffed.pageTitle.isNotBlank() || sniffed.thumbnail.isNotBlank()) {
                    pushMetaUpdate(
                        id = task.id,
                        title = sniffed.pageTitle.takeIf { it.isNotBlank() },
                        thumbnail = sniffed.thumbnail.takeIf { it.isNotBlank() }
                    )
                }
                val sniffHeaders = mapOf(
                    "Referer" to sniffed.referer,
                    "User-Agent" to sniffed.userAgent,
                    "Cookie" to sniffed.cookie
                )
                if (isStreamPlaylistUrl(sniffed.mediaUrl)) {
                    executeDownload(
                        task = task,
                        allowAutoRetry = false,
                        isResume = false,
                        useFallbackClient = false,
                        allowSniffer = false,
                        overrideUrl = sniffed.mediaUrl,
                        extraHeaders = sniffHeaders
                    )
                    return
                } else {
                    activeDownloads.incrementAndGet()
                    val sniffDir = File(baseWork, "dl_snf_$safeId")
                    if (sniffDir.exists()) sniffDir.deleteRecursively()
                    sniffDir.mkdirs()
                    try {
                        val file = downloadDirectHttp(task, sniffed.mediaUrl, sniffHeaders, sniffDir)
                        if (file != null && file.exists()) {
                            val sizeText = formatSize(file.length())
                            val realTitle = sniffed.pageTitle.takeIf { it.isNotBlank() }
                                ?: cleanDisplayTitle(file.name)
                            val saved = saveToPublicMedia(file, task.customFilename)
                            val playableUrl = buildPlayableMediaUrl(saved.path)
                            sniffDir.deleteRecursively()
                            callJs("window.KuroBridge && window.KuroBridge.onDownloadComplete(${JSONObject.quote(task.id)}, ${JSONObject.quote(saved.path)}, ${JSONObject.quote(sizeText)}, ${JSONObject.quote(playableUrl)}, ${JSONObject.quote(realTitle)})")
                            showToast(saved.toastText)
                            return
                        }
                    } finally {
                        sniffDir.deleteRecursively()
                        if (activeDownloads.get() > 0) activeDownloads.decrementAndGet()
                    }
                }
            }
        }

        if (finalErrorMsg.isNotEmpty()) {
            showToast(finalErrorMsg)
            callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote(finalErrorMsg)}, false)")
        }
    }

    private fun launchDownloadInternal(
        downloadId: String?,
        cleanUrl: String?,
        format: String?,
        title: String?,
        thumbnail: String?,
        mediaType: String?,
        customFilename: String?
    ) {
        val id = downloadId?.takeIf { it.isNotBlank() } ?: "dl_${System.currentTimeMillis()}"
        val url = cleanUrl?.trim().orEmpty()
        if (url.isEmpty()) {
            showToast("Empty URL")
            callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(id)}, 'Empty URL', false)")
            return
        }
        cancelledIds.remove(id)
        pausedIds.remove(id)
        val task = DownloadTask(
            id = id,
            url = url,
            format = format ?: "best",
            title = title ?: "Loading media...",
            thumbnail = thumbnail ?: "",
            mediaType = mediaType ?: "video",
            customFilename = customFilename ?: ""
        )
        downloadMeta[id] = task
        scope.launch {
            executeDownload(task, allowAutoRetry = true, isResume = false)
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun fetchMediaInfo(cleanUrl: String?) {
            val url = cleanUrl?.trim().orEmpty()
            scope.launch {
                if (isDirectDownloadUrl(url)) {
                    val fileName = url.substringBefore("?").substringAfterLast("/")
                    val ext = fileName.substringAfterLast(".", "mp4")
                    val json = JSONObject().apply {
                        put("url", url)
                        put("cleanUrl", url)
                        put("title", cleanDisplayTitle(fileName))
                        put("thumbnail", "")
                        put("duration", "")
                        put("author", "Direct Link")
                        put("platform", "Direct Link")
                        put("mediaType", inferMediaTypeFromExt(ext, "video"))
                    }
                    callJs("window.KuroBridge && window.KuroBridge.onMediaInfoResult(${JSONObject.quote(json.toString())})")
                    return@launch
                }

                var waits = 0
                while (!engineReady && engineInitError == null && waits < 35) {
                    delay(300)
                    waits++
                }
                if (!engineReady) {
                    callJs("window.KuroBridge && window.KuroBridge.onMediaInfoError(${JSONObject.quote(engineInitError ?: "Engine failed to initialize")})")
                    return@launch
                }
                if (updateMutex.isLocked) {
                    updateMutex.withLock { }
                }
                try {
                    val target = if (isSnapchatUrl(url)) resolveRedirectUrl(url, DESKTOP_CHROME_UA) else url
                    val req = YoutubeDLRequest(target)
                    applyRemoteRules(req, target, useFallback = false)
                    req.addOption("--no-playlist")
                    req.addOption("--no-warnings")
                    val info = YoutubeDL.getInstance().getInfo(req)
                    val json = JSONObject().apply {
                        put("url", target)
                        put("cleanUrl", target)
                        put("title", info.title ?: "Untitled Media")
                        put("thumbnail", info.thumbnail ?: "")
                        put("duration", formatDuration(info.duration))
                        put("author", info.uploader ?: info.extractor ?: "Web Media")
                        put("uploader", info.uploader ?: info.extractor ?: "Web Media")
                        put("platform", info.extractor ?: "Direct")
                    }
                    callJs("window.KuroBridge && window.KuroBridge.onMediaInfoResult(${JSONObject.quote(json.toString())})")
                } catch (t: Throwable) {
                    if (isSnapchatUrl(url)) {
                        val snap = extractSnapchatDirectMedia(url)
                        if (snap != null) {
                            val json = JSONObject().apply {
                                put("url", url)
                                put("cleanUrl", url)
                                put("title", snap.pageTitle.ifBlank { "Snapchat Video" })
                                put("thumbnail", snap.thumbnail)
                                put("duration", "")
                                put("author", "Snapchat")
                                put("platform", "Snapchat")
                                put("mediaType", "video")
                            }
                            callJs("window.KuroBridge && window.KuroBridge.onMediaInfoResult(${JSONObject.quote(json.toString())})")
                            return@launch
                        }
                    }
                    callJs("window.KuroBridge && window.KuroBridge.onMediaInfoError(${JSONObject.quote(extractCleanError(t.message))})")
                }
            }
        }

        @JavascriptInterface
        fun startDownload(
            downloadId: String?,
            cleanUrl: String?,
            format: String?,
            title: String?,
            thumbnail: String?,
            mediaType: String?,
            customFilename: String?
        ) {
            launchDownloadInternal(downloadId, cleanUrl, format, title, thumbnail, mediaType, customFilename)
        }

        @JavascriptInterface
        fun startDownload(
            downloadId: String?,
            cleanUrl: String?,
            format: String?,
            title: String?,
            thumbnail: String?,
            mediaType: String?
        ) {
            launchDownloadInternal(downloadId, cleanUrl, format, title, thumbnail, mediaType, null)
        }

        @JavascriptInterface
        fun startDownload(downloadId: String?, cleanUrl: String?, format: String?) {
            launchDownloadInternal(downloadId, cleanUrl, format, null, null, null, null)
        }

        @JavascriptInterface
        fun pauseDownload(downloadId: String?) {
            val id = downloadId ?: return
            pausedIds.add(id)
            try {
                YoutubeDL.getInstance().destroyProcessById(id)
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun resumeDownload(downloadId: String?) {
            val id = downloadId ?: return
            val task = downloadMeta[id] ?: return
            pausedIds.remove(id)
            cancelledIds.remove(id)
            scope.launch {
                executeDownload(task, allowAutoRetry = true, isResume = true)
            }
        }

        @JavascriptInterface
        fun cancelDownload(downloadId: String?) {
            val id = downloadId ?: return
            pausedIds.remove(id)
            cancelledIds.add(id)
            try {
                YoutubeDL.getInstance().destroyProcessById(id)
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun retryDownload(downloadId: String?) {
            val id = downloadId ?: return
            val task = downloadMeta[id] ?: return
            pausedIds.remove(id)
            cancelledIds.remove(id)
            scope.launch {
                executeDownload(task, allowAutoRetry = true, isResume = false)
            }
        }

        @JavascriptInterface
        fun getLocalMediaUri(filePath: String?): String {
            val path = filePath?.trim().orEmpty()
            if (path.isEmpty()) return ""
            return try {
                if (path.startsWith("content://")) {
                    val uri = Uri.parse(path)
                    val afd = contentResolver.openAssetFileDescriptor(uri, "r") ?: return ""
                    afd.close()
                    buildPlayableMediaUrl(path)
                } else {
                    val cleanPath = if (path.startsWith("file://")) {
                        Uri.parse(path).path ?: path.removePrefix("file://")
                    } else {
                        path
                    }
                    val file = File(cleanPath)
                    if (file.exists() && file.canRead()) buildPlayableMediaUrl(cleanPath) else ""
                }
            } catch (_: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun openFile(filePath: String?) {
            val path = filePath?.trim().orEmpty()
            if (path.isEmpty()) return
            runOnUiThread {
                try {
                    val uri = when {
                        path.startsWith("content://") -> Uri.parse(path)
                        path.startsWith("file://") -> Uri.parse(path)
                        path.startsWith("/") -> Uri.fromFile(File(path))
                        else -> {
                            showToast("File location unavailable")
                            return@runOnUiThread
                        }
                    }
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, contentResolver.getType(uri) ?: "*/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Open with"))
                } catch (_: Throwable) {
                    showToast("No app found to open this file")
                }
            }
        }

        @JavascriptInterface
        fun shareFile(filePath: String?) {
            val path = filePath?.trim().orEmpty()
            if (path.isEmpty()) return
            runOnUiThread {
                try {
                    val uri = when {
                        path.startsWith("content://") -> Uri.parse(path)
                        path.startsWith("file://") -> Uri.parse(path)
                        path.startsWith("/") -> Uri.fromFile(File(path))
                        else -> {
                            showToast("File location unavailable")
                            return@runOnUiThread
                        }
                    }
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = contentResolver.getType(uri) ?: "*/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Share media"))
                } catch (_: Throwable) {
                    showToast("Unable to share this file")
                }
            }
        }

        @JavascriptInterface
        fun openFolder(filePath: String?) {
            runOnUiThread {
                try {
                    val isGallery = filePath != null && (filePath.contains("/video/") || filePath.contains("/images/"))
                    val intent = if (isGallery) {
                        Intent(Intent.ACTION_VIEW, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                    } else {
                        Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                    }
                    startActivity(intent)
                } catch (_: Throwable) {
                    try {
                        startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS))
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        @JavascriptInterface
        fun showRewardedAd(purpose: String?, tierId: String?) {
            scope.launch {
                delay(1500)
                callJs("window.KuroBridge && window.KuroBridge.onRewardedAdComplete(${JSONObject.quote(purpose ?: "pass")}, ${JSONObject.quote(tierId ?: "quick")}, true)")
            }
        }

        @JavascriptInterface
        fun showInterstitialAd() {
            // Step 2: Real AdMob SDK hook
        }

        @JavascriptInterface
        fun updateEngine() {
            scope.launch {
                refreshRemoteRulesIfNeeded(force = true)
                runEngineUpdate(notifyUi = true)
            }
        }

        @JavascriptInterface
        fun setAutoUpdate(enabled: Boolean) {
            prefs.edit().putBoolean("auto_update", enabled).apply()
        }

        @JavascriptInterface
        fun setWifiOnly(enabled: Boolean) {
            prefs.edit().putBoolean("wifi_only", enabled).apply()
        }

        @JavascriptInterface
        fun getClipboardText(): String {
            return readClipboard()
        }

        @JavascriptInterface
        fun onPassStateChanged(isAdFree: Boolean) {
            prefs.edit().putBoolean("is_ad_free", isAdFree).apply()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
