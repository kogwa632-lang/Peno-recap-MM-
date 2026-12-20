package com.peno.recapmm

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermRequest: PermissionRequest? = null
    private var pendingNativeApiBase: String = "https://movie-recap-api-1-mehq.onrender.com"
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private lateinit var localVideoServer: LocalVideoServer

    private val appUrl = "https://movie-recap-app-tb8k.onrender.com"

    private fun saveLocalVideoUri(projectId: String, uri: Uri) {
        getSharedPreferences("peno_local_videos", MODE_PRIVATE)
            .edit().putString(projectId, uri.toString()).apply()
    }

    private fun getLocalVideoUri(projectId: String): Uri? {
        val s = getSharedPreferences("peno_local_videos", MODE_PRIVATE)
            .getString(projectId, null) ?: return null
        return try { Uri.parse(s) } catch (_: Exception) { null }
    }

    private fun isVideoUri(uri: Uri): Boolean {
        val mime = try { contentResolver.getType(uri) ?: "" } catch (_: Exception) { "" }
        if (mime.startsWith("video/")) return true
        val s = uri.toString().lowercase()
        return s.endsWith(".mp4") || s.endsWith(".mkv") || s.endsWith(".mov") || s.endsWith(".webm") || s.endsWith(".avi")
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        val data = result.data
        val pickedUri: Uri? = when {
            result.resultCode != RESULT_OK -> null
            data?.clipData != null && data.clipData!!.itemCount > 0 -> data.clipData!!.getItemAt(0).uri
            data?.data != null -> data.data
            else -> null
        }
        if (pickedUri != null && isVideoUri(pickedUri)) {
            callback?.onReceiveValue(null)
            try { contentResolver.takePersistableUriPermission(pickedUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            startOnDeviceFastFlow(pickedUri, pendingNativeApiBase)
            return@registerForActivityResult
        }
        val results: Array<Uri>? = when {
            result.resultCode != RESULT_OK -> null
            data?.clipData != null -> Array(data.clipData!!.itemCount) { i -> data.clipData!!.getItemAt(i).uri }
            data?.data != null -> arrayOf(data.data!!)
            else -> null
        }
        callback?.onReceiveValue(results)
    }

    private val nativeVideoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            emitJs("window.__onPenoNativeCancel && window.__onPenoNativeCancel();")
            return@registerForActivityResult
        }
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        startOnDeviceFastFlow(uri, pendingNativeApiBase)
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) pendingPermRequest?.grant(pendingPermRequest?.resources)
        else pendingPermRequest?.deny()
        pendingPermRequest = null
    }

    private val notiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private fun emitJs(script: String) {
        runOnUiThread {
            try { webView.evaluateJavascript(script, null) } catch (_: Exception) {}
        }
    }

    private fun startOnDeviceFastFlow(videoUri: Uri, apiBase: String) {
        val displayTitle = OnDeviceMediaEngine.queryDisplayName(this, videoUri)
        runOnUiThread { Toast.makeText(this, "⚡ ဖုန်းထဲမှာ အသံခွဲထုတ်နေပါပြီ...", Toast.LENGTH_SHORT).show() }
        BackgroundTaskService.start(this, "PENO · ဖုန်းထဲမှာ အသံခွဲထုတ်နေသည်", displayTitle, 0, 100)
        emitJs("window.__onPenoNativeProgress && window.__onPenoNativeProgress(1, " + JSONObject.quote("⚡ ဖုန်းထဲမှာတင် အသံခွဲထုတ်နေသည်...") + ");")

        bgExecutor.execute {
            try {
                val ext = OnDeviceMediaEngine.extractAudioFast(this, videoUri) { pct, msg ->
                    BackgroundTaskService.update(this, "PENO · ဖုန်းထဲမှာ အသံခွဲထုတ်နေသည်", msg, pct, 100)
                    emitJs("window.__onPenoNativeProgress && window.__onPenoNativeProgress($pct, " + JSONObject.quote(msg) + ");")
                }

                val audioMB = String.format("%.1f", ext.sizeBytes / (1024.0 * 1024.0))
                val upTitle = "PENO · အသံဖိုင် ($audioMB MB) တင်နေသည်"
                BackgroundTaskService.update(this, upTitle, "0% ($audioMB MB)", 1, 100)

                val res = OnDeviceMediaEngine.uploadAudioNative(apiBase, ext.audioFile, ext.title) { pct, msg ->
                    BackgroundTaskService.update(this, upTitle, msg, pct, 100)
                    emitJs("window.__onPenoNativeProgress && window.__onPenoNativeProgress($pct, " + JSONObject.quote("⚡ $msg") + ");")
                }

                try { ext.audioFile.delete() } catch (_: Exception) {}
                val projectId = res.getString("project_id")
                saveLocalVideoUri(projectId, videoUri)

                val payload = JSONObject().apply {
                    put("project_id", projectId)
                    put("title", ext.title)
                    put("duration", if (res.optDouble("duration", 0.0) > 0) res.optDouble("duration") else ext.durationSec)
                    put("audio_mb", audioMB)
                    put("local_uri", videoUri.toString())
                    put("local_stream_url", localVideoServer.getStreamUrl(projectId))
                }.toString()

                BackgroundTaskService.finish(this, "PENO · အသင့်ဖြစ်ပါပြီ ✅", "${ext.title} ($audioMB MB)")
                emitJs("window.__onPenoNativeUploadDone && window.__onPenoNativeUploadDone($payload);")
            } catch (e: Exception) {
                val errMsg = e.message ?: "Error"
                BackgroundTaskService.stop(this)
                runOnUiThread { Toast.makeText(this, "Error: $errMsg", Toast.LENGTH_LONG).show() }
                emitJs("window.__onPenoNativeError && window.__onPenoNativeError(" + JSONObject.quote(errMsg) + ");")
            }
        }
    }

    private fun startOnDeviceSceneCutExport(projectId: String, apiBase: String, title: String, scenesJson: String) {
        val localUri = getLocalVideoUri(projectId)
        if (localUri == null) {
            emitJs("window.__onPenoNativeExportError && window.__onPenoNativeExportError(" + JSONObject.quote("မူလဗီဒီယိုဖိုင် မတွေ့ပါ — ဖိုင်ကို ပြန်ရွေးပေးပါ။") + ");")
            return
        }
        BackgroundTaskService.start(this, "PENO · Recap Video ထုတ်နေသည်", title, 5, 100)
        bgExecutor.execute {
            try {
                val res = OnDeviceSceneCutter.cutAndMuxToVault(
                    this, localUri, apiBase, projectId, title, scenesJson
                ) { pct, msg ->
                    BackgroundTaskService.update(this, "PENO · Recap Video ထုတ်နေသည်", msg, pct, 100)
                    emitJs("window.__onPenoNativeExportProgress && window.__onPenoNativeExportProgress($pct, " + JSONObject.quote(msg) + ");")
                }
                val streamUrl = localVideoServer.getStreamUrl("vault:${res.exportId}")
                val payload = JSONObject().apply {
                    put("id", res.exportId)
                    put("file_name", res.fileName)
                    put("title", title)
                    put("duration", res.durationSec)
                    put("stream_url", streamUrl)
                    put("vault_saved", true)
                }.toString()
                BackgroundTaskService.finish(this, "PENO · App ထဲသိမ်းပြီး ✅", "မှတ်တမ်း tab မှာ ကြည့်/Save နိုင်ပါပြီ")
                emitJs("window.__onPenoNativeExportDone && window.__onPenoNativeExportDone($payload);")
            } catch (e: Exception) {
                val msg = e.message ?: "Export Error"
                BackgroundTaskService.stop(this)
                runOnUiThread { Toast.makeText(this, "Error: $msg", Toast.LENGTH_LONG).show() }
                emitJs("window.__onPenoNativeExportError && window.__onPenoNativeExportError(" + JSONObject.quote(msg) + ");")
            }
        }
    }

    private fun startOnDeviceExport(projectId: String, apiBase: String, title: String) {
        val localUri = getLocalVideoUri(projectId)
        if (localUri == null) {
            emitJs("window.__onPenoNativeExportError && window.__onPenoNativeExportError(" + JSONObject.quote("မူလဗီဒီယိုဖိုင် မတွေ့ပါ — ဖိုင်ကို ပြန်ရွေးပေးပါ။") + ");")
            return
        }
        BackgroundTaskService.start(this, "PENO · ဗီဒီယို ထုတ်နေသည်", title, 5, 100)
        bgExecutor.execute {
            try {
                val outName = OnDeviceMediaEngine.muxLocalVideoWithServerAudio(
                    this, localUri, apiBase, projectId, title
                ) { pct, msg ->
                    BackgroundTaskService.update(this, "PENO · ဗီဒီယို ထုတ်နေသည်", msg, pct, 100)
                    emitJs("window.__onPenoNativeExportProgress && window.__onPenoNativeExportProgress($pct, " + JSONObject.quote(msg) + ");")
                }
                BackgroundTaskService.finish(this, "PENO · Export ပြီးပါပြီ ✅", "Movies/PENO/$outName")
                emitJs("window.__onPenoNativeExportDone && window.__onPenoNativeExportDone(" + JSONObject.quote(outName) + ");")
            } catch (e: Exception) {
                val msg = e.message ?: "Export Error"
                BackgroundTaskService.stop(this)
                runOnUiThread { Toast.makeText(this, "Error: $msg", Toast.LENGTH_LONG).show() }
                emitJs("window.__onPenoNativeExportError && window.__onPenoNativeExportError(" + JSONObject.quote(msg) + ");")
            }
        }
    }

    inner class PenoBgBridge {
        @JavascriptInterface fun isAvailable(): Boolean = true
        @JavascriptInterface fun start(title: String, text: String, progress: Int, max: Int) = BackgroundTaskService.start(this@MainActivity, title, text, progress, max)
        @JavascriptInterface fun update(title: String, text: String, progress: Int, max: Int) = BackgroundTaskService.update(this@MainActivity, title, text, progress, max)
        @JavascriptInterface fun finish(title: String, text: String) = BackgroundTaskService.finish(this@MainActivity, title, text)
        @JavascriptInterface fun stop() = BackgroundTaskService.stop(this@MainActivity)
    }

    inner class PenoNativeBridge {
        @JavascriptInterface fun isOnDeviceReady(): Boolean = true
        @JavascriptInterface fun hasLocalVideo(projectId: String): Boolean = getLocalVideoUri(projectId) != null
        @JavascriptInterface fun getLocalVideoStreamUrl(projectId: String): String = if (getLocalVideoUri(projectId) != null && ::localVideoServer.isInitialized) localVideoServer.getStreamUrl(projectId) else ""
        @JavascriptInterface fun pickVideoFast(apiBase: String) {
            pendingNativeApiBase = if (apiBase.isNotBlank()) apiBase else "https://movie-recap-api-1-mehq.onrender.com"
            runOnUiThread {
                try { nativeVideoPickerLauncher.launch(arrayOf("video/*")) }
                catch (e: Exception) { emitJs("window.__onPenoNativeError && window.__onPenoNativeError(" + JSONObject.quote(e.message ?: "Picker Error") + ");") }
            }
        }
        @JavascriptInterface fun exportLocalVideo(projectId: String, apiBase: String, title: String) {
            startOnDeviceSceneCutExport(projectId, apiBase.ifBlank { "https://movie-recap-api-1-mehq.onrender.com" }, title.ifBlank { "recap" }, "[]")
        }
        @JavascriptInterface fun exportLocalVideoWithScenes(projectId: String, apiBase: String, title: String, scenesJson: String) {
            startOnDeviceSceneCutExport(projectId, apiBase.ifBlank { "https://movie-recap-api-1-mehq.onrender.com" }, title.ifBlank { "recap" }, scenesJson.ifBlank { "[]" })
        }
        @JavascriptInterface fun listVaultExports(): String = OnDeviceSceneCutter.listVaultJson(this@MainActivity, if (::localVideoServer.isInitialized) localVideoServer else null)
        @JavascriptInterface fun saveVaultToGallery(exportId: String): String {
            return try {
                val savedPath = OnDeviceSceneCutter.saveVaultToGallery(this@MainActivity, exportId)
                JSONObject().apply { put("ok", true); put("path", savedPath) }.toString()
            } catch (e: Exception) {
                JSONObject().apply { put("ok", false); put("error", e.message ?: "Save Error") }.toString()
            }
        }
        @JavascriptInterface fun deleteVaultExport(exportId: String): Boolean = OnDeviceSceneCutter.deleteVaultExport(this@MainActivity, exportId)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        localVideoServer = LocalVideoServer(this) { pid ->
            if (pid.startsWith("vault:")) {
                val f = OnDeviceSceneCutter.getVaultFile(this, pid.removePrefix("vault:"))
                if (f != null && f.exists()) Uri.fromFile(f) else null
            } else {
                getLocalVideoUri(pid)
            }
        }
        localVideoServer.start()
        Toast.makeText(this, "⚡ PENO v1.2.2 Ready", Toast.LENGTH_SHORT).show()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notiPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        webView = findViewById(R.id.webView)
        webView.setBackgroundColor(0xFF070B14.toInt())
        webView.overScrollMode = WebView.OVER_SCROLL_NEVER
        webView.clearCache(true)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.addJavascriptInterface(PenoBgBridge(), "PenoBG")
        webView.addJavascriptInterface(PenoNativeBridge(), "PenoNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val host = uri.host ?: ""
                if (host.contains("onrender.com")) return false
                return try { startActivity(Intent(Intent.ACTION_VIEW, uri)); true } catch (_: Exception) { false }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (wantsAudio && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingPermRequest = request
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    request.grant(request.resources)
                }
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                val req = DownloadManager.Request(Uri.parse(url))
                req.setMimeType(mimeType)
                req.addRequestHeader("User-Agent", userAgent)
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                dm.enqueue(req)
                Toast.makeText(this, "Downloading: $fileName", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack()
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })

        if (savedInstanceState == null) webView.loadUrl("$appUrl?v=${System.currentTimeMillis()}")
        else webView.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        if (::localVideoServer.isInitialized) localVideoServer.stop()
        bgExecutor.shutdownNow()
        super.onDestroy()
    }
}
