package jp.skb58.audipo2

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

class BackgroundAudioWebView(context: Context) : WebView(context) {
    @Volatile
    var keepVisibleInBackground: Boolean = false

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (visibility != View.GONE && visibility != View.INVISIBLE) {
            super.onWindowVisibilityChanged(visibility)
        } else if (keepVisibleInBackground) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }
}

class MainActivity : AppCompatActivity() {

    companion object {
        private const val APP_URL = "https://skb58.github.io/audipo2/"
        private const val PREF_URIS = "audipo2_uri_map"
    }

    private lateinit var webView: BackgroundAudioWebView
    private lateinit var bridgeServer: LocalBridgeServer
    private val ioExecutor = Executors.newCachedThreadPool()

    private var webFileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPickFilesReqId: Int = -1
    private var pendingPickFolderReqId: Int = -1
    private var pendingWebPermReq: PermissionRequest? = null
    private var pendingExternalIntentJson: String? = null
    private var pageLoadedOnce = false
    private var notifPermRequestedOnce = false

    private var hasActiveBgNotification = false
    private var lastBgTitle: String = "Audipo2"
    private var lastBgSubtitle: String = "バックグラウンド再生中"

    private val notifActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (!::webView.isInitialized) return
            when (action) {
                BgAudioService.ACTION_NOTIF_PAUSE -> {
                    webView.evaluateJavascript(
                        "(function(){var b=document.getElementById('btnPlayPause');if(b&&b.classList.contains('playing'))b.click();})();",
                        null
                    )
                }
                BgAudioService.ACTION_NOTIF_RESUME -> {
                    // 通知タップの特権タイミングで即座に Foreground Service へ復帰してから再生開始
                    updateBgAudioService(true, lastBgTitle, lastBgSubtitle)
                    webView.evaluateJavascript(
                        "(function(){var b=document.getElementById('btnPlayPause');if(b&&!b.classList.contains('playing'))b.click();})();",
                        null
                    )
                }
                BgAudioService.ACTION_NOTIF_REWIND -> {
                    webView.evaluateJavascript(
                        "(function(){var b=document.getElementById('btnRewind3');if(b)b.click();})();",
                        null
                    )
                }
                BgAudioService.ACTION_NOTIF_FORWARD -> {
                    webView.evaluateJavascript(
                        "(function(){var b=document.getElementById('btnForward3');if(b)b.click();})();",
                        null
                    )
                }
                BgAudioService.ACTION_NOTIF_DISMISS -> {
                    hasActiveBgNotification = false
                    webView.keepVisibleInBackground = false
                    BgAudioService.dismiss(this@MainActivity)
                    webView.evaluateJavascript(
                        "(function(){var b=document.getElementById('btnPlayPause');if(b&&b.classList.contains('playing'))b.click();})();",
                        null
                    )
                }
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 拒否されてもForeground Service自体は継続動作する */ }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingWebPermReq
        pendingWebPermReq = null
        if (req != null) {
            if (granted) req.grant(req.resources) else req.deny()
        }
    }

    private val webFileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = webFileCallback
        webFileCallback = null
        if (cb == null) return@registerForActivityResult
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            cb.onReceiveValue(null)
            return@registerForActivityResult
        }
        val uris = extractUrisFromIntent(result.data!!)
        uris.forEach { persistReadPermissionAndIndex(it) }
        cb.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
    }

    private val nativePickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val reqId = pendingPickFilesReqId
        pendingPickFilesReqId = -1
        if (reqId < 0) return@registerForActivityResult
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            rejectBridge(reqId, "AbortError")
            return@registerForActivityResult
        }
        val uris = extractUrisFromIntent(result.data!!)
        val arr = JSONArray()
        for (uri in uris) {
            persistReadPermissionAndIndex(uri)
            arr.put(buildUriMetaJson(uri))
        }
        resolveBridge(reqId, arr.toString())
    }

    private val nativePickFolderLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val reqId = pendingPickFolderReqId
        pendingPickFolderReqId = -1
        if (reqId < 0) return@registerForActivityResult
        val treeUri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || treeUri == null) {
            rejectBridge(reqId, "AbortError")
            return@registerForActivityResult
        }
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(treeUri, flags)
        } catch (_: Exception) {
            try {
                contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
        }
        val doc = DocumentFile.fromTreeUri(this, treeUri)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val obj = JSONObject()
            .put("treeUri", treeUri.toString())
            .put("docUri", docUri.toString())
            .put("name", doc?.name ?: "選択フォルダ")
        resolveBridge(reqId, obj.toString())
    }

    @SuppressLint("SetJavaScriptEnabled", "UnspecifiedRegisterReceiverFlag")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val filter = IntentFilter().apply {
            addAction(BgAudioService.ACTION_NOTIF_PAUSE)
            addAction(BgAudioService.ACTION_NOTIF_RESUME)
            addAction(BgAudioService.ACTION_NOTIF_REWIND)
            addAction(BgAudioService.ACTION_NOTIF_FORWARD)
            addAction(BgAudioService.ACTION_NOTIF_DISMISS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(notifActionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(notifActionReceiver, filter)
        }

        bridgeServer = LocalBridgeServer(applicationContext) { file, fileName, mimeType ->
            runOnUiThread { shareLocalFileViaFileProvider(file, fileName, mimeType) }
        }
        bridgeServer.start()

        webView = BackgroundAudioWebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
        }

        webView.addJavascriptInterface(AndroidJsBridge(), "_AudipoAndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith("https://skb58.github.io/audipo2")) return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    true
                } catch (_: Exception) {
                    false
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                pageLoadedOnce = true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val origin = request.origin?.toString() ?: ""
                if (!origin.startsWith("https://skb58.github.io")) {
                    request.deny()
                    return
                }
                val needsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (needsAudio && ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    pendingWebPermReq = request
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    request.grant(request.resources)
                }
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                webFileCallback?.onReceiveValue(null)
                webFileCallback = filePathCallback
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                webFileChooserLauncher.launch(intent)
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    moveTaskToBack(true)
                }
            }
        })

        handleIncomingIntent(intent, deliverLive = false)
        webView.loadUrl(APP_URL)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent, deliverLive = pageLoadedOnce)
    }

    override fun onDestroy() {
        try { unregisterReceiver(notifActionReceiver) } catch (_: Exception) {}
        hasActiveBgNotification = false
        if (::webView.isInitialized) webView.keepVisibleInBackground = false
        BgAudioService.dismiss(this)
        bridgeServer.stop()
        super.onDestroy()
    }

    private fun updateBgAudioService(isPlaying: Boolean, title: String, subtitle: String) {
        if (title.isNotBlank()) lastBgTitle = title
        if (subtitle.isNotBlank()) lastBgSubtitle = subtitle

        if (isPlaying) {
            hasActiveBgNotification = true
            webView.keepVisibleInBackground = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !notifPermRequestedOnce &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermRequestedOnce = true
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (BgAudioService.isForeground) {
                BgAudioService.updatePlayingNotification(this, lastBgTitle, lastBgSubtitle)
            } else {
                val svcIntent = Intent(this, BgAudioService::class.java).apply {
                    action = BgAudioService.ACTION_START
                    putExtra(BgAudioService.EXTRA_TITLE, lastBgTitle)
                    putExtra(BgAudioService.EXTRA_SUBTITLE, lastBgSubtitle)
                }
                try {
                    ContextCompat.startForegroundService(this, svcIntent)
                } catch (_: Exception) {}
            }
        } else {
            webView.keepVisibleInBackground = false
            if (hasActiveBgNotification) {
                // 通知は消さず「一時停止中（再開・閉じるボタン付き）」に切替＆WakeLock解放
                BgAudioService.enterPausedState(this, lastBgTitle, lastBgSubtitle)
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?, deliverLive: Boolean) {
        if (intent == null) return
        val action = intent.action ?: return
        val payload = JSONObject()

        if (action == Intent.ACTION_VIEW && intent.data != null) {
            val uri = intent.data!!
            persistReadPermissionAndIndex(uri)
            payload.put("files", JSONArray().put(buildUriMetaJson(uri)))
        } else if (action == Intent.ACTION_SEND) {
            val streamUri = getParcelableUriExtra(intent, Intent.EXTRA_STREAM)
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (streamUri != null) {
                persistReadPermissionAndIndex(streamUri)
                payload.put("files", JSONArray().put(buildUriMetaJson(streamUri)))
            } else if (!text.isNullOrBlank()) {
                payload.put("text", text)
            }
        }

        if (payload.length() == 0) return
        val json = payload.toString()
        if (deliverLive) {
            val quoted = JSONObject.quote(json)
            runOnUiThread {
                webView.evaluateJavascript("window.__audipoOnNativeIntent && window.__audipoOnNativeIntent($quoted);", null)
            }
        } else {
            pendingExternalIntentJson = json
        }
    }

    @Suppress("DEPRECATION")
    private fun getParcelableUriExtra(intent: Intent, key: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            intent.getParcelableExtra(key)
        }
    }

    private fun extractUrisFromIntent(data: Intent): List<Uri> {
        val list = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { list.add(it) }
            }
        } else {
            data.data?.let { list.add(it) }
        }
        return list
    }

    private fun persistReadPermissionAndIndex(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
        val meta = buildUriMetaJson(uri)
        val name = meta.optString("name", "")
        val size = meta.optLong("size", 0L)
        if (name.isNotEmpty() && size > 0L) {
            getSharedPreferences(PREF_URIS, Context.MODE_PRIVATE)
                .edit()
                .putString("${name}::${size}", uri.toString())
                .apply()
        }
    }

    private fun buildUriMetaJson(uri: Uri): JSONObject {
        var name = uri.lastPathSegment ?: "audio.wav"
        var size = 0L
        var lastModified = System.currentTimeMillis()
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                    val mIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (mIdx >= 0 && !c.isNull(mIdx)) lastModified = c.getLong(mIdx)
                }
            }
        } catch (_: Exception) {}
        if (size <= 0L) {
            try {
                contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
                    if (fd.statSize > 0L) size = fd.statSize
                }
            } catch (_: Exception) {}
        }
        return JSONObject()
            .put("ok", size > 0L)
            .put("uri", uri.toString())
            .put("name", name)
            .put("size", size)
            .put("lastModified", lastModified)
            .put("mimeType", mime)
    }

    private fun shareContentUriInternal(uri: Uri, fileName: String, mimeType: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType.ifBlank { contentResolver.getType(uri) ?: "audio/*" }
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, fileName)
                clipData = ClipData.newUri(contentResolver, fileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, fileName))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun shareLocalFileViaFileProvider(file: File, fileName: String, mimeType: String) {
        val uri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", file)
        shareContentUriInternal(uri, fileName, mimeType)
    }

    private fun resolveBridge(reqId: Int, jsonStr: String) {
        val quoted = JSONObject.quote(jsonStr)
        runOnUiThread {
            webView.evaluateJavascript("window.__audipoBridgeResolve && window.__audipoBridgeResolve($reqId, $quoted);", null)
        }
    }

    private fun rejectBridge(reqId: Int, errMsg: String) {
        val quoted = JSONObject.quote(errMsg)
        runOnUiThread {
            webView.evaluateJavascript("window.__audipoBridgeReject && window.__audipoBridgeReject($reqId, $quoted);", null)
        }
    }

    inner class AndroidJsBridge {
        @JavascriptInterface
        fun getServerConfigJson(): String = JSONObject()
            .put("port", bridgeServer.port)
            .put("token", bridgeServer.authToken)
            .put("appVersion", "1.0.1")
            .toString()

        @JavascriptInterface
        fun setBackgroundPlaybackState(isPlaying: Boolean, title: String, subtitle: String) {
            runOnUiThread {
                updateBgAudioService(isPlaying, title, subtitle)
            }
        }

        @JavascriptInterface
        fun shareContentUri(uriStr: String, fileName: String, mimeType: String): Boolean {
            val uri = Uri.parse(uriStr)
            runOnUiThread { shareContentUriInternal(uri, fileName, mimeType) }
            return true
        }

        @JavascriptInterface
        fun findSavedUriByMeta(origName: String, size: Long): String {
            return getSharedPreferences(PREF_URIS, Context.MODE_PRIVATE)
                .getString("${origName}::${size}", "") ?: ""
        }

        @JavascriptInterface
        fun statUri(uriStr: String): String {
            return try {
                val uri = Uri.parse(uriStr)
                buildUriMetaJson(uri).toString()
            } catch (_: Exception) {
                JSONObject().put("ok", false).toString()
            }
        }

        @JavascriptInterface
        fun pickFiles(reqId: Int) {
            runOnUiThread {
                pendingPickFilesReqId = reqId
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                nativePickFilesLauncher.launch(intent)
            }
        }

        @JavascriptInterface
        fun pickFolder(reqId: Int) {
            runOnUiThread {
                pendingPickFolderReqId = reqId
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                nativePickFolderLauncher.launch(intent)
            }
        }

        @JavascriptInterface
        fun listDirectory(reqId: Int, treeUriStr: String, docUriStr: String) {
            ioExecutor.execute {
                try {
                    val treeUri = Uri.parse(treeUriStr)
                    val parentDocId = if (docUriStr.isNotBlank() && docUriStr != treeUriStr) {
                        DocumentsContract.getDocumentId(Uri.parse(docUriStr))
                    } else {
                        DocumentsContract.getTreeDocumentId(treeUri)
                    }
                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
                    val dirs = JSONArray()
                    val files = JSONArray()
                    val projection = arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED
                    )
                    contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                        while (c.moveToNext()) {
                            val docId = c.getString(0) ?: continue
                            val name = c.getString(1) ?: continue
                            val mime = c.getString(2) ?: "application/octet-stream"
                            val size = if (c.isNull(3)) 0L else c.getLong(3)
                            val mod = if (c.isNull(4)) 0L else c.getLong(4)
                            val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                dirs.put(JSONObject().put("name", name).put("docUri", childUri.toString()))
                            } else {
                                files.put(
                                    JSONObject()
                                        .put("uri", childUri.toString())
                                        .put("name", name)
                                        .put("size", size)
                                        .put("lastModified", mod)
                                        .put("mimeType", mime)
                                )
                            }
                        }
                    }
                    resolveBridge(reqId, JSONObject().put("dirs", dirs).put("files", files).toString())
                } catch (e: Exception) {
                    rejectBridge(reqId, e.message ?: "list_failed")
                }
            }
        }

        @JavascriptInterface
        fun createSubDirectory(treeUriStr: String, docUriStr: String, name: String): String {
            return try {
                val parent = DocumentFile.fromTreeUri(this@MainActivity, Uri.parse(docUriStr.ifBlank { treeUriStr }))
                val created = parent?.createDirectory(name)
                if (created != null) {
                    JSONObject().put("ok", true).put("docUri", created.uri.toString()).put("name", created.name ?: name).toString()
                } else {
                    JSONObject().put("ok", false).toString()
                }
            } catch (_: Exception) {
                JSONObject().put("ok", false).toString()
            }
        }

        @JavascriptInterface
        fun consumePendingIntentJson(): String {
            val cur = pendingExternalIntentJson ?: ""
            pendingExternalIntentJson = null
            return cur
        }
    }
}
