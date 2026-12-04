package com.topjohnwu.magisk.ui.module

import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import com.topjohnwu.superuser.nio.FileSystemManager
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

internal class ModuleWebUIPathHandler(
    moduleDir: String,
    webRootPath: String,
    private val fs: FileSystemManager,
    private val state: ModuleWebUIState,
) : WebViewAssetLoader.PathHandler {

    private val moduleRoot = File(moduleDir).canonicalFile
    private val webRoot = File(webRootPath).canonicalFile.also {
        require(it.parentFile == moduleRoot && it.name == "webroot")
    }
    private val webRootPrefix = webRoot.path + File.separator

    override fun handle(path: String): WebResourceResponse {
        if (path == "internal/insets.css") {
            return response("text/css", state.insets.css)
        }
        if (path == "internal/colors.css") {
            return response("text/css", "")
        }

        return runCatching {
            val file = File(webRoot, path).canonicalFile
            if (!file.path.startsWith(webRootPrefix)) return@runCatching notFound()

            val remoteFile = fs.getFile(file.absolutePath)
            if (!remoteFile.isFile) return@runCatching notFound()

            val mimeType = if (file.extension.equals("svgz", ignoreCase = true)) {
                "image/svg+xml"
            } else {
                MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(file.extension.lowercase()) ?: "text/plain"
            }
            val stream = remoteFile.newInputStream().let {
                if (file.extension.equals("svgz", ignoreCase = true)) GZIPInputStream(it) else it
            }
            WebResourceResponse(mimeType, null, stream)
        }.getOrElse { notFound() }
    }

    private fun response(mimeType: String, text: String) = WebResourceResponse(
        mimeType,
        "utf-8",
        ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8)),
    )

    private fun notFound() = WebResourceResponse(
        "text/plain",
        "utf-8",
        404,
        "Not Found",
        emptyMap(),
        ByteArrayInputStream(byteArrayOf()),
    )
}

internal data class ModuleWebUIInsets(
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
) {
    val css get() = """
        :root {
          --safe-area-inset-top: ${top}px;
          --safe-area-inset-right: ${right}px;
          --safe-area-inset-bottom: ${bottom}px;
          --safe-area-inset-left: ${left}px;
          --window-inset-top: var(--safe-area-inset-top, 0px);
          --window-inset-right: var(--safe-area-inset-right, 0px);
          --window-inset-bottom: var(--safe-area-inset-bottom, 0px);
          --window-inset-left: var(--safe-area-inset-left, 0px);
          --f7-safe-area-top: var(--window-inset-top, 0px) !important;
          --f7-safe-area-right: var(--window-inset-right, 0px) !important;
          --f7-safe-area-bottom: var(--window-inset-bottom, 0px) !important;
          --f7-safe-area-left: var(--window-inset-left, 0px) !important;
        }
    """.trimIndent()

    val js get() = """
        (() => {
          const style = document.documentElement.style;
          style.setProperty('--safe-area-inset-top', '${top}px');
          style.setProperty('--safe-area-inset-right', '${right}px');
          style.setProperty('--safe-area-inset-bottom', '${bottom}px');
          style.setProperty('--safe-area-inset-left', '${left}px');
        })();
    """.trimIndent()
}

internal class ModuleWebUIState(
    val moduleId: String,
    val moduleName: String,
    val moduleDir: String,
) {
    lateinit var webView: android.webkit.WebView
    var filePathCallback: android.webkit.ValueCallback<Array<android.net.Uri>>? = null
    var onSaveFileRequest: ((ByteArray, String, String) -> Unit)? = null
    var insets = ModuleWebUIInsets()
    var isEdgeToEdgeEnabled = false
    var bridge: ModuleWebUIBridge? = null
}