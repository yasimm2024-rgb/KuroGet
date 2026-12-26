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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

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

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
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
                        assetLoader.shouldInterceptRequest(request.url)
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
        initEngineAndAutoUpdate()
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
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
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

    private fun initEngineAndAutoUpdate() {
        scope.launch {
            delay(600)
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
                engineInitError = null

                val autoUpdate = prefs.getBoolean("auto_update", true)
                val lastUpdate = prefs.getLong("last_update_ms", 0L)
                val hoursSince = (System.currentTimeMillis() - lastUpdate) / (1000 * 60 * 60)
                if (autoUpdate && (lastUpdate == 0L || hoursSince >= 24)) {
                    runEngineUpdate(notifyUi = false)
                }
            } catch (t: Throwable) {
                engineInitError = "${t.javaClass.simpleName}: ${t.message}"
                Log.e("KuroGet", "Engine init failed", t)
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
                showToast("Engine ready: $version")
                if (notifyUi) {
                    callJs("window.KuroBridge && window.KuroBridge.onEngineUpdateResult(true, ${JSONObject.quote(version)}, ${JSONObject.quote(formatIso(now))})")
                }
            } else {
                showToast("Update failed: ${lastErr.take(90)}")
                if (notifyUi) {
                    callJs("window.KuroBridge && window.KuroBridge.onEngineUpdateResult(false, ${JSONObject.quote(lastErr)}, ${JSONObject.quote(formatIso(now))})")
                }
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
        if (totalSecs <= 0) return "0:00"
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

    private fun saveToPublicDownloads(sourceFile: File, preferredName: String): String {
        val ext = sourceFile.extension.lowercase(Locale.US).ifBlank { "mp4" }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"

        val displayName = if (preferredName.isNotBlank() && !preferredName.endsWith("_media.$ext", ignoreCase = true)) {
            val base = preferredName.substringBeforeLast(".").replace(Regex("[^a-zA-Z0-9._-]"), "_").take(60)
            if (base.isNotBlank()) "$base.$ext" else sourceFile.name
        } else {
            sourceFile.name
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/KuroGet")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return sourceFile.absolutePath
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            sourceFile.delete()
            return uri.toString()
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "KuroGet"
            )
            if (!dir.exists()) dir.mkdirs()
            val dest = File(dir, displayName)
            sourceFile.copyTo(dest, overwrite = true)
            sourceFile.delete()
            return dest.absolutePath
        }
    }

    private suspend fun executeDownload(
        task: DownloadTask,
        allowAutoRetry: Boolean,
        isResume: Boolean = false,
        useFallbackClient: Boolean = false
    ) {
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

        // Wait if startup update is running, or force first-time update off old bundled 2025 version
        if (updateMutex.isLocked || (prefs.getBoolean("auto_update", true) && prefs.getLong("last_update_ms", 0L) == 0L)) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 1, '', 'Updating engine...')")
            if (prefs.getLong("last_update_ms", 0L) == 0L) {
                runEngineUpdate(notifyUi = false)
            } else {
                updateMutex.withLock { /* wait until ongoing update completes */ }
            }
        }

        if (prefs.getBoolean("wifi_only", false) && !isOnWifi()) {
            val err = "Wi-Fi Only mode is enabled in Settings."
            showToast(err)
            callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote(err)}, false)")
            return
        }

        activeDownloads.incrementAndGet()
        val safeId = task.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val baseWork = getExternalFilesDir(null) ?: cacheDir
        val tempDir = File(baseWork, "dl_$safeId")
        if (!isResume && tempDir.exists()) tempDir.deleteRecursively()
        if (!tempDir.exists()) tempDir.mkdirs()

        val request = YoutubeDLRequest(task.url)
        val fmt = task.format.lowercase(Locale.US)
        when {
            fmt.contains("audio") || fmt.contains("mp3") -> {
                request.addOption("-x")
                request.addOption("--audio-format", "mp3")
            }
            fmt.contains("1080") -> {
                request.addOption("-f", "bestvideo[height<=1080][ext=mp4]+bestaudio[ext=m4a]/best[height<=1080][ext=mp4]/best[height<=1080]/best")
                request.addOption("--merge-output-format", "mp4")
            }
            fmt.contains("720") -> {
                request.addOption("-f", "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[height<=720][ext=mp4]/best[height<=720]/best")
                request.addOption("--merge-output-format", "mp4")
            }
            else -> {
                request.addOption("-f", "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/bestvideo+bestaudio/best")
                request.addOption("--merge-output-format", "mp4")
            }
        }
        if (useFallbackClient && isYouTubeUrl(task.url)) {
            request.addOption("--extractor-args", "youtube:player_client=android_vr,android,ios")
        }
        request.addOption("--force-ipv4")
        request.addOption("--no-warnings")
        request.addOption("--no-playlist")
        request.addOption("--continue")
        request.addOption("--newline")
        request.addOption("--restrict-filenames")
        request.addOption("--no-mtime")
        request.addOption("--socket-timeout", "25")
        request.addOption("--retries", "3")
        request.addOption("-o", File(tempDir, "%(title).50s_%(id)s.%(ext)s").absolutePath)

        callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 2, '', 'Connecting...')")

        var shouldRetry = false
        var finalErrorMsg = ""

        try {
            YoutubeDL.getInstance().execute(request, task.id) { progress, eta, line ->
                val pct = if (progress.isNaN() || progress < 0f) 2f else progress.coerceIn(2f, 99f)
                val pctStr = String.format(Locale.US, "%.1f", pct)
                val speed = Regex("""([0-9.]+[KMG]i?B/s)""").find(line)?.groupValues?.get(1) ?: ""
                val status = when {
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

            val outputFile = tempDir.listFiles()
                ?.filter {
                    it.isFile &&
                        !it.name.endsWith(".part") &&
                        !it.name.endsWith(".ytdl") &&
                        !it.name.endsWith(".tmp")
                }
                ?.maxByOrNull { it.length() }

            if (outputFile != null && outputFile.exists()) {
                callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, 100, '', 'Saving...')")
                val sizeText = formatSize(outputFile.length())
                val savedPath = saveToPublicDownloads(outputFile, task.customFilename)
                tempDir.deleteRecursively()
                callJs("window.KuroBridge && window.KuroBridge.onDownloadComplete(${JSONObject.quote(task.id)}, ${JSONObject.quote(savedPath)}, ${JSONObject.quote(sizeText)}, ${JSONObject.quote(savedPath)})")
                showToast("Saved to Downloads/KuroGet")
            } else {
                tempDir.deleteRecursively()
                val err = "Downloaded file not found."
                showToast(err)
                callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote(err)}, false)")
            }
        } catch (t: Throwable) {
            if (pausedIds.contains(task.id)) return
            tempDir.deleteRecursively()
            if (cancelledIds.remove(task.id)) return

            if (allowAutoRetry) {
                shouldRetry = true
            } else {
                finalErrorMsg = extractCleanError(t.message)
            }
        } finally {
            if (activeDownloads.get() > 0) {
                activeDownloads.decrementAndGet()
            }
        }

        if (shouldRetry) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote("Updating engine & retrying...")}, true)")
            runEngineUpdate(notifyUi = false)
            executeDownload(task, allowAutoRetry = false, isResume = false, useFallbackClient = true)
        } else if (finalErrorMsg.isNotEmpty()) {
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
            title = title ?: "Media",
            thumbnail = thumbnail ?: "",
            mediaType = mediaType ?: "video",
            customFilename = customFilename ?: ""
        )
        downloadMeta[id] = task
        showToast("Starting download...")
        scope.launch {
            executeDownload(task, allowAutoRetry = true, isResume = false)
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun fetchMediaInfo(cleanUrl: String?) {
            val url = cleanUrl?.trim().orEmpty()
            scope.launch {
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
                    val info = YoutubeDL.getInstance().getInfo(url)
                    val json = JSONObject().apply {
                        put("url", url)
                        put("cleanUrl", url)
                        put("title", info.title ?: "Untitled Media")
                        put("thumbnail", info.thumbnail ?: "")
                        put("duration", formatDuration(info.duration))
                        put("author", info.uploader ?: info.extractor ?: "Web Media")
                        put("uploader", info.uploader ?: info.extractor ?: "Web Media")
                        put("platform", info.extractor ?: "Direct")
                    }
                    callJs("window.KuroBridge && window.KuroBridge.onMediaInfoResult(${JSONObject.quote(json.toString())})")
                } catch (t: Throwable) {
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
        fun openFile(filePath: String?) {
            val path = filePath ?: return
            runOnUiThread {
                try {
                    val uri = Uri.parse(path)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, contentResolver.getType(uri) ?: "*/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Open with"))
                } catch (_: Throwable) {
                }
            }
        }

        @JavascriptInterface
        fun shareFile(filePath: String?) {
            val path = filePath ?: return
            runOnUiThread {
                try {
                    val uri = Uri.parse(path)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = contentResolver.getType(uri) ?: "*/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Share media"))
                } catch (_: Throwable) {
                }
            }
        }

        @JavascriptInterface
        fun openFolder(filePath: String?) {
            runOnUiThread {
                try {
                    val intent = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                    startActivity(intent)
                } catch (_: Throwable) {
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
            // Phase 4: Ad SDK hook
        }

        @JavascriptInterface
        fun updateEngine() {
            scope.launch {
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
