package com.topjohnwu.magisk.ui.module

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.R as CoreR
import com.topjohnwu.magisk.core.utils.RootUtils
import com.topjohnwu.magisk.ui.MagiskTheme
import com.topjohnwu.magisk.ui.applySystemBarStyle
import com.topjohnwu.superuser.nio.FileSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class ModuleWebUIActivity : ComponentActivity() {

    private var moduleId = ""
    private var moduleName = ""
    private var moduleDir = ""
    private var webRootPath = ""
    private var fileSystem by mutableStateOf<FileSystemManager?>(null)
    private var loadError by mutableStateOf<String?>(null)
    private var webUiState: ModuleWebUIState? = null
    private var pendingSave: ByteArray? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = webUiState?.filePathCallback ?: return@registerForActivityResult
        val data = result.data
        val uris = if (result.resultCode == RESULT_OK && data != null) {
            when {
                data.clipData != null -> Array(data.clipData!!.itemCount) { index ->
                    data.clipData!!.getItemAt(index).uri
                }
                data.data != null -> arrayOf(data.data!!)
                else -> null
            }
        } else null
        callback.onReceiveValue(uris)
        webUiState?.filePathCallback = null
    }

    private val saveFileLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = if (result.resultCode == RESULT_OK) result.data?.data else null
        val data = pendingSave
        pendingSave = null
        if (uri != null && data != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { it.write(data) }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySystemBarStyle()

        moduleId = intent.getStringExtra(EXTRA_MODULE_ID).orEmpty()
        if (!moduleId.matches(MODULE_ID_PATTERN) || moduleId == "." || moduleId == "..") {
            finish()
            return
        }
        moduleName = intent.getStringExtra(EXTRA_MODULE_NAME).orEmpty().ifBlank { moduleId }
        moduleDir = "${Const.MODULE_PATH}/$moduleId"
        webRootPath = "$moduleDir/webroot"

        setContent {
            MagiskTheme {
                ModuleWebUIScreen(
                    moduleName = moduleName,
                    loading = fileSystem == null && loadError == null,
                    error = loadError,
                    onBack = ::finish,
                    content = {
                        fileSystem?.let { fs ->
                            AndroidView(
                                factory = { createWebView(fs) },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    },
                )
            }
        }

        lifecycleScope.launch {
            runCatching {
                val fs = withContext(Dispatchers.IO) {
                    RootUtils.fs
                }
                val module = fs.getFile(moduleDir)
                val entry = module.getChildFile("webroot").getChildFile("index.html")
                check(entry.isFile) { getString(CoreR.string.module_webui_missing) }
                fs
            }.onSuccess {
                fileSystem = it
            }.onFailure {
                loadError = it.message ?: getString(CoreR.string.module_webui_error)
            }
        }
    }

    override fun onDestroy() {
        webUiState?.bridge?.destroy()
        webUiState?.webView?.destroy()
        webUiState = null
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(fs: FileSystemManager): WebView {
        val state = ModuleWebUIState(moduleId, moduleName, moduleDir)
        val webView = WebView(this)
        state.webView = webView
        state.onSaveFileRequest = ::requestSaveFile
        webUiState = state

        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain(WEB_DOMAIN)
            .addPathHandler("/", ModuleWebUIPathHandler(moduleDir, webRootPath, fs, state))
            .build()

        val bridge = ModuleWebUIBridge(this, state)
        state.bridge = bridge
        webView.addJavascriptInterface(bridge, "ksu")
        webView.addJavascriptInterface(bridge.downloadInterface, "ksu_download")
        webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            bridge.downloadInterface.download(url, contentDisposition, mimeType)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }

        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            val density = resources.displayMetrics.density
            val systemInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            state.insets = ModuleWebUIInsets(
                top = (systemInsets.top / density).toInt(),
                right = (systemInsets.right / density).toInt(),
                bottom = (systemInsets.bottom / density).toInt(),
                left = (systemInsets.left / density).toInt(),
            )
            if (state.isEdgeToEdgeEnabled) {
                view.evaluateJavascript(state.insets.js, null)
            }
            insets
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val uri = request.url
                if (uri.scheme == ICON_SCHEME && uri.host == ICON_HOST) {
                    return loadAppIcon(uri.lastPathSegment)
                }
                return assetLoader.shouldInterceptRequest(uri)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val uri = request.url
                if (uri.scheme == "https" && uri.host == WEB_DOMAIN) return false
                if (request.isForMainFrame && uri.scheme in setOf("http", "https")) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (url?.startsWith(WEB_ORIGIN) == true) {
                    view.evaluateJavascript(DOWNLOAD_JS, null)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                state.filePathCallback?.onReceiveValue(null)
                state.filePathCallback = filePathCallback
                val chooser = fileChooserParams?.createIntent()
                    ?: Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
                if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    chooser.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return runCatching {
                    fileChooserLauncher.launch(chooser)
                    true
                }.getOrElse {
                    state.filePathCallback?.onReceiveValue(null)
                    state.filePathCallback = null
                    false
                }
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean = AlertDialog.Builder(this@ModuleWebUIActivity)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                .setOnCancelListener { result?.cancel() }
                .show().let { true }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean = AlertDialog.Builder(this@ModuleWebUIActivity)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                .setOnCancelListener { result?.cancel() }
                .show().let { true }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?,
            ): Boolean {
                val input = EditText(this@ModuleWebUIActivity).apply { setText(defaultValue) }
                AlertDialog.Builder(this@ModuleWebUIActivity)
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm(input.text.toString()) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }
        }

        webView.loadUrl(WEB_ENTRY_URL)
        return webView
    }

    private fun loadAppIcon(packageName: String?): WebResourceResponse? {
        if (packageName.isNullOrBlank()) return null
        return runCatching {
            val drawable = packageManager.getApplicationIcon(packageName)
            val bitmap = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            val bytes = ByteArrayOutputStream().also {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }.toByteArray()
            WebResourceResponse("image/png", null, bytes.inputStream())
        }.getOrNull()
    }

    private fun requestSaveFile(data: ByteArray, fileName: String, mimeType: String) {
        runOnUiThread {
            pendingSave = data
            runCatching {
                saveFileLauncher.launch(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = mimeType.ifBlank { "application/octet-stream" }
                        putExtra(Intent.EXTRA_TITLE, fileName)
                    }
                )
            }.onFailure {
                pendingSave = null
            }
        }
    }

    internal fun setFullScreen(enabled: Boolean) {
        runOnUiThread {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            if (enabled) controller.hide(WindowInsetsCompat.Type.systemBars())
            else controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    internal fun updateWebInsets(enabled: Boolean) {
        runOnUiThread {
            webUiState?.isEdgeToEdgeEnabled = enabled
            webUiState?.webView?.let { webView ->
                ViewCompat.requestApplyInsets(webView)
                webView.evaluateJavascript(webUiState?.insets?.js.orEmpty(), null)
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @androidx.compose.runtime.Composable
    private fun ModuleWebUIScreen(
        moduleName: String,
        loading: Boolean,
        error: String?,
        onBack: () -> Unit,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(moduleName) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(com.topjohnwu.magisk.core.R.string.back),
                            )
                        }
                    },
                )
            },
        ) { padding ->
            when {
                loading -> Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
                error != null -> Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                }
                else -> Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                ) { content() }
            }
        }
    }

    companion object {
        private const val EXTRA_MODULE_ID = "module_id"
        private const val EXTRA_MODULE_NAME = "module_name"
        private const val WEB_DOMAIN = "mui.kernelsu.org"
        private const val WEB_ORIGIN = "https://$WEB_DOMAIN/"
        private const val WEB_ENTRY_URL = "${WEB_ORIGIN}index.html"
        private const val ICON_SCHEME = "ksu"
        private const val ICON_HOST = "icon"
        private val MODULE_ID_PATTERN = Regex("[A-Za-z0-9._-]+")

        private val DOWNLOAD_JS = """
            (() => {
              if (window.ksu_download_enabled) return;
              window.ksu_download_enabled = true;
              const blobs = new Map();
              const createObjectURL = URL.createObjectURL.bind(URL);
              URL.createObjectURL = value => {
                const url = createObjectURL(value);
                if (value instanceof Blob) blobs.set(url, value);
                return url;
              };
              const revokeObjectURL = URL.revokeObjectURL.bind(URL);
              URL.revokeObjectURL = url => {
                setTimeout(() => blobs.delete(url), 10000);
                revokeObjectURL(url);
              };
              const saveLink = async link => {
                const parsed = new URL(link.href, location.href);
                const name = link.download || parsed.pathname.split('/').pop() || 'download.bin';
                if (parsed.protocol === 'blob:' || parsed.protocol === 'data:' || parsed.host === '$WEB_DOMAIN') {
                  const blob = parsed.protocol === 'blob:' && blobs.has(parsed.href)
                    ? blobs.get(parsed.href) : await (await fetch(parsed.href)).blob();
                  if (blob.size > 16777216) return;
                  const reader = new FileReader();
                  reader.onload = () => ksu_download.save(reader.result.split(',')[1], name, blob.type);
                  reader.readAsDataURL(blob);
                } else {
                  ksu_download.download(parsed.href, null, null);
                }
              };
              document.addEventListener('click', event => {
                const link = event.target.closest('a[download]');
                if (link) { event.preventDefault(); saveLink(link); }
              }, true);
            })();
        """.trimIndent()

        fun launch(context: Context, moduleId: String, moduleName: String) {
            context.startActivity(
                Intent(context, ModuleWebUIActivity::class.java)
                    .putExtra(EXTRA_MODULE_ID, moduleId)
                    .putExtra(EXTRA_MODULE_NAME, moduleName)
            )
        }
    }
}