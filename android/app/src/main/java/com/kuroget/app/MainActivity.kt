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
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {

    private var webView: WebView? = null
    private var engineReady = false
    private var engineInitError: String? = null
    private var pendingSharedText: String? = null
    private var lastDetectedClipboard: String? = null

    private val errorHandler = CoroutineExceptionHandler { _, throwable ->
        engineInitError = "${throwable.javaClass.simpleName}: ${throwable.message}"
        Log.e("KuroGet", "Background error", throwable)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errorHandler)
    private val prefs by lazy { getSharedPreferences("kuroget_prefs", Context.MODE_PRIVATE) }
    private val downloadMeta = ConcurrentHashMap<String, DownloadTask>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()

    data class DownloadTask(
        val id: String,
        val url: String,
        val format: String,
        val title: String,
        val thumbnail: String,
        val mediaType: String
    )

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#050505")
        window.navigationBarColor = Color.parseColor("#050505")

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
            setBackgroundColor(Color.parseColor("#050505"))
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
            delay(1500)
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
                engineInitError = null

                val autoUpdate = prefs.getBoolean("auto_update", true)
                val lastUpdate = prefs.getLong("last_update_ms", 0L)
                val hoursSince = (System.currentTimeMillis() - lastUpdate) / (1000 * 60 * 60)
                if (autoUpdate && hoursSince >= 24) {
                    runEngineUpdate(notifyUi = false)
                }
            } catch (t: Throwable) {
                engineInitError = "${t.javaClass.simpleName}: ${t.message}"
                Log.e("KuroGet", "Engine init failed", t)
            }
        }
    }

    private fun runEngineUpdate(notifyUi: Boolean) {
        try {
            YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
            val now = System.currentTimeMillis()
            prefs.edit().putLong("last_update_ms", now).apply()
            val version = YoutubeDL.getInstance().version(applicationContext) ?: "NIGHTLY"
            val iso = formatIso(now)
            if (notifyUi) {
                callJs("window.KuroBridge && window.KuroBridge.onEngineUpdateResult(true, ${JSONObject.quote(version)}, ${JSONObject.quote(iso)})")
            }
        } catch (t: Throwable) {
            if (notifyUi) {
                callJs("window.KuroBridge && window.KuroBridge.onEngineUpdateResult(false, ${JSONObject.quote(t.message ?: "Update failed")}, ${JSONObject.quote(formatIso(System.currentTimeMillis()))})")
            }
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

    private fun saveToPublicDownloads(sourceFile: File): String {
        val ext = sourceFile.extension.lowercase(Locale.US)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, sourceFile.name)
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
            val dest = File(dir, sourceFile.name)
            sourceFile.copyTo(dest, overwrite = true)
            sourceFile.delete()
            return dest.absolutePath
        }
    }

    private fun executeDownload(task: DownloadTask, allowAutoRetry: Boolean) {
        if (!engineReady) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote(engineInitError ?: "Engine is still starting, try again in 5s.")}, false)")
            return
        }

        if (prefs.getBoolean("wifi_only", false) && !isOnWifi()) {
            callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote("Wi-Fi Only mode is enabled in Settings.")}, false)")
            return
        }

        val tempDir = File(cacheDir, "dl_${task.id}")
        if (tempDir.exists()) tempDir.deleteRecursively()
        tempDir.mkdirs()

        val request = YoutubeDLRequest(task.url)
        val fmt = task.format.lowercase(Locale.US)
        when {
            fmt.contains("audio") || fmt.contains("mp3") -> {
                request.addOption("-x")
                request.addOption("--audio-format", "mp3")
            }
            fmt.contains("1080") -> {
                request.addOption("-f", "bestvideo[height<=1080]+bestaudio/best[height<=1080]/best")
                request.addOption("--merge-output-format", "mp4")
            }
            fmt.contains("720") -> {
                request.addOption("-f", "bestvideo[height<=720]+bestaudio/best[height<=720]/best")
                request.addOption("--merge-output-format", "mp4")
            }
            else -> {
                request.addOption("-f", "bestvideo+bestaudio/best")
                request.addOption("--merge-output-format", "mp4")
            }
        }
        request.addOption("--no-mtime")
        request.addOption("-o", File(tempDir, "%(title).60s_%(id)s.%(ext)s").absolutePath)

        try {
            YoutubeDL.getInstance().execute(request, task.id) { progress, eta, line ->
                val pct = progress.coerceIn(0f, 100f)
                val speed = Regex("""([0-9.]+[KMG]i?B/s)""").find(line)?.groupValues?.get(1) ?: ""
                val status = if (pct >= 99f) "Finalizing..." else if (eta > 0) "ETA ${eta}s" else "Downloading..."
                callJs("window.KuroBridge && window.KuroBridge.onDownloadProgress(${JSONObject.quote(task.id)}, $pct, ${JSONObject.quote(speed)}, ${JSONObject.quote(status)})")
            }

            if (cancelledIds.remove(task.id)) {
                tempDir.deleteRecursively()
                return
            }

            val outputFile = tempDir.listFiles()?.maxByOrNull { it.lastModified() }
            if (outputFile != null && outputFile.exists()) {
                val sizeText = formatSize(outputFile.length())
                val savedPath = saveToPublicDownloads(outputFile)
                tempDir.deleteRecursively()
                callJs("window.KuroBridge && window.KuroBridge.onDownloadComplete(${JSONObject.quote(task.id)}, ${JSONObject.quote(savedPath)}, ${JSONObject.quote(sizeText)})")
            } else {
                tempDir.deleteRecursively()
                callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote("File not found after download.")}, false)")
            }
        } catch (t: Throwable) {
            tempDir.deleteRecursively()
            if (cancelledIds.remove(task.id)) return

            if (allowAutoRetry) {
                callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote("Updating engine & retrying...")}, true)")
                runEngineUpdate(notifyUi = false)
                executeDownload(task, allowAutoRetry = false)
            } else {
                callJs("window.KuroBridge && window.KuroBridge.onDownloadError(${JSONObject.quote(task.id)}, ${JSONObject.quote(t.message ?: "Download failed")}, false)")
            }
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun fetchMediaInfo(cleanUrl: String) {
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
                try {
                    val info = YoutubeDL.getInstance().getInfo(cleanUrl)
                    val json = JSONObject().apply {
                        put("url", cleanUrl)
                        put("title", info.title ?: "Untitled Media")
                        put("thumbnail", info.thumbnail ?: "")
                        put("duration", formatDuration(info.duration))
                        put("author", info.uploader ?: info.extractor ?: "Web Media")
                        put("uploader", info.uploader ?: info.extractor ?: "Web Media")
                        put("platform", info.extractor ?: "Direct")
                    }
                    callJs("window.KuroBridge && window.KuroBridge.onMediaInfoResult(${JSONObject.quote(json.toString())})")
                } catch (t: Throwable) {
                    callJs("window.KuroBridge && window.KuroBridge.onMediaInfoError(${JSONObject.quote(t.message ?: "Could not fetch media info")})")
                }
            }
        }

        @JavascriptInterface
        fun startDownload(
            downloadId: String,
            cleanUrl: String,
            format: String,
            title: String,
            thumbnail: String,
            mediaType: String
        ) {
            cancelledIds.remove(downloadId)
            val task = DownloadTask(downloadId, cleanUrl, format, title, thumbnail, mediaType)
            downloadMeta[downloadId] = task
            scope.launch {
                executeDownload(task, allowAutoRetry = true)
            }
        }

        @JavascriptInterface
        fun cancelDownload(downloadId: String) {
            cancelledIds.add(downloadId)
            try {
                YoutubeDL.getInstance().destroyProcessById(downloadId)
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun retryDownload(downloadId: String) {
            val task = downloadMeta[downloadId] ?: return
            cancelledIds.remove(downloadId)
            scope.launch {
                executeDownload(task, allowAutoRetry = true)
            }
        }

        @JavascriptInterface
        fun openFile(filePath: String) {
            runOnUiThread {
                try {
                    val uri = Uri.parse(filePath)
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
        fun shareFile(filePath: String) {
            runOnUiThread {
                try {
                    val uri = Uri.parse(filePath)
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
        fun openFolder(filePath: String) {
            runOnUiThread {
                try {
                    val intent = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                    startActivity(intent)
                } catch (_: Throwable) {
                }
            }
        }

        @JavascriptInterface
        fun showRewardedAd(purpose: String, tierId: String) {
            scope.launch {
                delay(1500)
                callJs("window.KuroBridge && window.KuroBridge.onRewardedAdComplete(${JSONObject.quote(purpose)}, ${JSONObject.quote(tierId)}, true)")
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
