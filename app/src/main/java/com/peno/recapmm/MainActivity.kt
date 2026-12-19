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

    private val appUrl = "https://movie-recap-app-tb8k.onrender.com"

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        val data = result.data
        val results: Array<Uri>? = when {
            result.resultCode != RESULT_OK -> null
            data?.clipData != null -> Array(data.clipData!!.itemCount) { i -> data.clipData!!.getItemAt(i).uri }
            data?.data != null -> arrayOf(data.data!!)
            else -> null
        }
        callback.onReceiveValue(results)
        filePathCallback = null
    }

    private val nativeVideoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            emitJs("window.__onPenoNativeCancel && window.__onPenoNativeCancel();")
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
        startOnDeviceFastFlow(uri, pendingNativeApiBase)
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingPermRequest?.grant(pendingPermRequest?.resources)
        } else {
            pendingPermRequest?.deny()
        }
        pendingPermRequest = null
    }

    private val notiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private fun emitJs(script: String) {
        runOnUiThread {
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Exception) {}
        }
    }

    /**
     * Force-binds the native on-device audio extractor onto the file picker buttons
     * even if the loaded web page is cached or older.
     */
    private fun injectOnDeviceBridge() {
        val js = """
            (function(){
              if (!window.PenoNative || typeof window.PenoNative.isOnDeviceReady !== 'function') return;
              if (window.__penoNativeHookedV111) return;
              window.__penoNativeHookedV111 = true;

              function getBase(){
                try {
                  if (typeof getApiBase === 'function') return getApiBase();
                } catch(_) {}
                return localStorage.getItem('peno_api_base') || 'https://movie-recap-api-1-mehq.onrender.com';
              }

              window.__nativeIsTr = window.__nativeIsTr || false;
              if (typeof window.__onPenoNativeProgress !== 'function') {
                window.__onPenoNativeProgress = function(pct, msg) {
                  var pWrap = document.getElementById(window.__nativeIsTr ? 'trProgressWrap' : 'progressWrap');
                  var pBar = document.getElementById(window.__nativeIsTr ? 'trProgressBar' : 'progressBar');
                  var st = document.getElementById(window.__nativeIsTr ? 'trUploadStatus' : 'uploadStatus');
                  if (pWrap) pWrap.style.display = 'block';
                  if (pBar) pBar.style.width = Math.max(2, Math.min(100, pct)) + '%';
                  if (st) st.innerText = msg || (pct + '%');
                };
              }
              if (typeof window.__onPenoNativeCancel !== 'function') {
                window.__onPenoNativeCancel = function() {
                  var pWrap = document.getElementById(window.__nativeIsTr ? 'trProgressWrap' : 'progressWrap');
                  if (pWrap) pWrap.style.display = 'none';
                };
              }
              if (typeof window.__onPenoNativeError !== 'function') {
                window.__onPenoNativeError = function(msg) {
                  var pWrap = document.getElementById(window.__nativeIsTr ? 'trProgressWrap' : 'progressWrap');
                  var st = document.getElementById(window.__nativeIsTr ? 'trUploadStatus' : 'uploadStatus');
                  if (pWrap) pWrap.style.display = 'none';
                  if (st) st.innerText = '❌ Error: ' + msg;
                };
              }

              // Capture clicks on any file-picker button or input[type=file][accept*=video]
              document.addEventListener('click', function(ev) {
                var target = ev.target;
                if (!target) return;
                var inp = target.closest ? target.closest('input[type="file"]') : null;
                if (inp && (inp.id === 'fileInput' || inp.id === 'trFileInput')) {
                  ev.preventDefault();
                  ev.stopPropagation();
                  ev.stopImmediatePropagation();
                  window.__nativeIsTr = (inp.id === 'trFileInput');
                  if (typeof _nativeIsTr !== 'undefined') _nativeIsTr = window.__nativeIsTr;
                  var pWrap = document.getElementById(window.__nativeIsTr ? 'trProgressWrap' : 'progressWrap');
                  var st = document.getElementById(window.__nativeIsTr ? 'trUploadStatus' : 'uploadStatus');
                  if (pWrap) pWrap.style.display = 'block';
                  if (st) st.innerText = '⚡ ဖုန်းထဲက ဗီဒီယို ရွေးချယ်နေသည် (On-Device)...';
                  window.PenoNative.pickVideoFast(getBase());
                  return false;
                }
                var btn = target.closest ? target.closest('button') : null;
                if (btn) {
                  var oc = btn.getAttribute('onclick') || '';
                  if (oc.indexOf('fileInput') !== -1 || oc.indexOf('trFileInput') !== -1) {
                    ev.preventDefault();
                    ev.stopPropagation();
                    ev.stopImmediatePropagation();
                    window.__nativeIsTr = (oc.indexOf('trFileInput') !== -1);
                    if (typeof _nativeIsTr !== 'undefined') _nativeIsTr = window.__nativeIsTr;
                    var pWrap2 = document.getElementById(window.__nativeIsTr ? 'trProgressWrap' : 'progressWrap');
                    var st2 = document.getElementById(window.__nativeIsTr ? 'trUploadStatus' : 'uploadStatus');
                    if (pWrap2) pWrap2.style.display = 'block';
                    if (st2) st2.innerText = '⚡ ဖုန်းထဲက ဗီဒီယို ရွေးချယ်နေသည် (On-Device)...';
                    window.PenoNative.pickVideoFast(getBase());
                    return false;
                  }
                }
              }, true);

              // Also override direct uploadLocalFile calls for video files
              if (typeof window.showToast === 'function') {
                setTimeout(function(){ window.showToast('⚡ On-Device v1.1.1 Ready'); }, 400);
              }
            })();
        """.trimIndent()
        emitJs(js)
    }

    private fun startOnDeviceFastFlow(videoUri: Uri, apiBase: String) {
        val displayTitle = OnDeviceMediaEngine.queryDisplayName(this, videoUri)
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
                emitJs("window.__onPenoNativeProgress && window.__onPenoNativeProgress(1, " + JSONObject.quote("⚡ အသံဖိုင် ($audioMB MB) ပဲ တင်နေသည်...") + ");")

                val res = OnDeviceMediaEngine.uploadAudioNative(apiBase, ext.audioFile, ext.title) { pct, msg ->
                    BackgroundTaskService.update(this, upTitle, msg, pct, 100)
                    emitJs("window.__onPenoNativeProgress && window.__onPenoNativeProgress($pct, " + JSONObject.quote("⚡ $msg") + ");")
                }

                try { ext.audioFile.delete() } catch (_: Exception) {}

                val payload = JSONObject().apply {
                    put("project_id", res.getString("project_id"))
                    put("title", ext.title)
                    put("duration", if (res.optDouble("duration", 0.0) > 0) res.optDouble("duration") else ext.durationSec)
                    put("audio_mb", audioMB)
                    put("local_uri", videoUri.toString())
                }.toString()

                BackgroundTaskService.finish(this, "PENO · အသင့်ဖြစ်ပါပြီ ✅", "${ext.title} ($audioMB MB)")
                emitJs("window.__onPenoNativeUploadDone && window.__onPenoNativeUploadDone($payload);")
            } catch (e: Exception) {
                val errMsg = e.message ?: "Error"
                BackgroundTaskService.stop(this)
                emitJs("window.__onPenoNativeError && window.__onPenoNativeError(" + JSONObject.quote(errMsg) + ");")
            }
        }
    }

    inner class PenoBgBridge {
        @JavascriptInterface
        fun isAvailable(): Boolean = true

        @JavascriptInterface
        fun start(title: String, text: String, progress: Int, max: Int) {
            BackgroundTaskService.start(this@MainActivity, title, text, progress, max)
        }

        @JavascriptInterface
        fun update(title: String, text: String, progress: Int, max: Int) {
            BackgroundTaskService.update(this@MainActivity, title, text, progress, max)
        }

        @JavascriptInterface
        fun finish(title: String, text: String) {
            BackgroundTaskService.finish(this@MainActivity, title, text)
        }

        @JavascriptInterface
        fun stop() {
            BackgroundTaskService.stop(this@MainActivity)
        }
    }

    inner class PenoNativeBridge {
        @JavascriptInterface
        fun isOnDeviceReady(): Boolean = true

        @JavascriptInterface
        fun pickVideoFast(apiBase: String) {
            pendingNativeApiBase = if (apiBase.isNotBlank()) apiBase else "https://movie-recap-api-1-mehq.onrender.com"
            runOnUiThread {
                try {
                    nativeVideoPickerLauncher.launch(arrayOf("video/*"))
                } catch (e: Exception) {
                    emitJs("window.__onPenoNativeError && window.__onPenoNativeError(" + JSONObject.quote(e.message ?: "Picker Error") + ");")
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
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
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    false
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectOnDeviceBridge()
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
                    val intent = fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }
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
                if (wantsAudio && ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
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
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        if (savedInstanceState == null) {
            webView.loadUrl("$appUrl?v=${System.currentTimeMillis()}")
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        bgExecutor.shutdownNow()
        super.onDestroy()
    }
}
