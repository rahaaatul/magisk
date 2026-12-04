package com.topjohnwu.magisk.ui.module

import android.app.DownloadManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Environment
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebSettings
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import com.topjohnwu.magisk.core.R as CoreR
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils
import com.topjohnwu.superuser.internal.UiThreadHandler
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuFileOutputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale

internal class ModuleWebUIBridge(
    private val activity: ModuleWebUIActivity,
    private val state: ModuleWebUIState,
) {
    private val webView get() = state.webView
    private val packageManager get() = activity.packageManager
    private val installedApps by lazy {
        packageManager.getInstalledPackages(PackageManager.GET_META_DATA).mapNotNull { info ->
            val app = info.applicationInfo ?: return@mapNotNull null
            InstalledApp(info, packageManager.getApplicationLabel(app).toString())
        }
    }

    val downloadInterface = ModuleWebUIDownloadInterface(activity, state)
    private val outputStreamInterface = ModuleWebUIFileOutputStreamInterface()

    @JavascriptInterface
    fun exec(command: String): String = rootShell().use { ShellUtils.fastCmd(it, command) }

    @JavascriptInterface
    fun exec(command: String, callback: String) = exec(command, null, callback)

    @JavascriptInterface
    fun exec(command: String, options: String?, callback: String) {
        val stdout = ArrayList<String>()
        val stderr = ArrayList<String>()
        val result = rootShell().use { shell ->
            shell.newJob()
                .add(commandWithOptions(command, options))
                .to(stdout, stderr)
                .exec()
        }
        val js = """
            (() => {
              try { $callback(${result.code}, ${JSONObject.quote(stdout.joinToString("\n"))}, ${JSONObject.quote(stderr.joinToString("\n"))}); }
              catch (error) { console.error(error); }
            })();
        """.trimIndent()
        webView.post { webView.evaluateJavascript(js, null) }
    }

    @JavascriptInterface
    fun spawn(command: String, args: String, options: String?, callback: String) {
        val argv = JSONArray(args)
        val commandLine = buildString {
            append(command.shellQuote())
            for (index in 0 until argv.length()) {
                append(' ')
                append(argv.getString(index).shellQuote())
            }
        }
        val stdout = object : CallbackList<String>(UiThreadHandler::runAndWait) {
            override fun onAddElement(value: String) = emit(callback, "stdout", value)
        }
        val stderr = object : CallbackList<String>(UiThreadHandler::runAndWait) {
            override fun onAddElement(value: String) = emit(callback, "stderr", value)
        }
        val shell = rootShell()
        val future = shell.newJob()
            .add(commandWithOptions(commandLine, options))
            .to(stdout, stderr)
            .enqueue()

        CompletableFuture.supplyAsync { future.get() }
            .thenAccept { result ->
                emit(callback, "exit", result.code.toString(), isNumeric = true)
                if (result.code != 0) {
                    emitError(callback, result.code, result.err.joinToString("\n"))
                }
            }
            .whenComplete { _, _ -> runCatching { shell.close() } }
    }

    @JavascriptInterface
    fun toast(message: String) {
        webView.post { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }
    }

    @JavascriptInterface
    fun fullScreen(enabled: Boolean) {
        activity.setFullScreen(enabled)
        enableEdgeToEdge(enabled)
    }

    @JavascriptInterface
    fun enableEdgeToEdge(enabled: Boolean = true) {
        activity.updateWebInsets(enabled)
    }

    @JavascriptInterface
    fun enableInsets(enabled: Boolean = true) = enableEdgeToEdge(enabled)

    @JavascriptInterface
    fun moduleInfo(): String = JSONObject().apply {
        put("moduleDir", state.moduleDir)
        put("id", state.moduleId)
    }.toString()

    @JavascriptInterface
    fun listPackages(type: String): String {
        val packages = installedApps.asSequence()
            .filter { app ->
                val isSystem = ((app.info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
                when (type.lowercase(Locale.ROOT)) {
                    "system" -> isSystem
                    "user" -> !isSystem
                    else -> true
                }
            }
            .map { it.info.packageName }
            .sorted()
        val result = JSONArray()
        packages.forEach { result.put(it) }
        return result.toString()
    }

    @JavascriptInterface
    fun getPackagesInfo(packageNamesJson: String): String {
        val requested = JSONArray(packageNamesJson)
        val apps = installedApps.associateBy { it.info.packageName }
        return JSONArray().apply {
            for (index in 0 until requested.length()) {
                val packageName = requested.getString(index)
                val app = apps[packageName]
                if (app == null) {
                    put(JSONObject().put("packageName", packageName).put("error", "Package not found or inaccessible"))
                } else {
                    val applicationInfo = app.info.applicationInfo
                    put(JSONObject().apply {
                        put("packageName", app.info.packageName)
                        put("versionName", app.info.versionName ?: "")
                        put("versionCode", PackageInfoCompat.getLongVersionCode(app.info))
                        put("appLabel", app.label)
                        put("isSystem", applicationInfo?.let {
                            (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        } ?: JSONObject.NULL)
                        put("uid", applicationInfo?.uid ?: JSONObject.NULL)
                    })
                }
            }
        }.toString()
    }

    @JavascriptInterface
    fun exit() = activity.finish()

    @JavascriptInterface
    fun fileOutputStream(): ModuleWebUIFileOutputStreamInterface = outputStreamInterface

    fun destroy() = outputStreamInterface.closeAll()

    private fun emit(callback: String, event: String, value: String, isNumeric: Boolean = false) {
        val jsValue = if (isNumeric) value else JSONObject.quote(value)
        val dispatch = if (event == "stdout" || event == "stderr") {
            "$callback.$event.emit('data', $jsValue)"
        } else {
            "$callback.emit('$event', $jsValue)"
        }
        val js = """
            (() => {
              try { $dispatch; }
              catch (error) { console.error(error); }
            })();
        """.trimIndent()
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun emitError(callback: String, code: Int, message: String) {
        val js = """
            (() => {
              try {
                const error = new Error(${JSONObject.quote(message)});
                error.exitCode = $code;
                $callback.emit('error', error);
              } catch (error) { console.error(error); }
            })();
        """.trimIndent()
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun commandWithOptions(command: String, options: String?): String {
        if (options.isNullOrBlank()) return command
        val parsed = JSONObject(options)
        return buildString {
            val cwd = parsed.optString("cwd")
            if (cwd.isNotEmpty()) append("cd ${cwd.shellQuote()} && ")
            parsed.optJSONObject("env")?.let { env ->
                val keys = env.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    require(ENV_KEY_PATTERN.matches(key))
                    append("export $key=${env.getString(key).shellQuote()}; ")
                }
            }
            append(command)
        }
    }

    private fun rootShell() = Shell.Builder.create()
        .setFlags(Shell.FLAG_MOUNT_MASTER)
        .build()

    private fun String.shellQuote(): String = "'${replace("'", "'\\''")}'"

    private data class InstalledApp(val info: PackageInfo, val label: String)

    companion object {
        private val ENV_KEY_PATTERN = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}

internal class ModuleWebUIDownloadInterface(
    private val activity: ModuleWebUIActivity,
    private val state: ModuleWebUIState,
) {
    @JavascriptInterface
    fun download(url: String, contentDisposition: String?, mimeType: String?) {
        runCatching {
            val manager = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = DownloadManager.Request(url.toUri()).apply {
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setTitle(fileName)
                if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
                CookieManager.getInstance().getCookie(url)?.takeIf(String::isNotBlank)?.let {
                    addRequestHeader("Cookie", it)
                }
                addRequestHeader("User-Agent", WebSettings.getDefaultUserAgent(activity))
            }
            manager.enqueue(request)
            state.webView.post {
                Toast.makeText(activity, CoreR.string.module_webui_download_started, Toast.LENGTH_SHORT).show()
            }
        }.onFailure { error ->
            state.webView.post {
                Toast.makeText(activity, error.message ?: activity.getString(CoreR.string.module_webui_download_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    @JavascriptInterface
    fun save(base64: String, fileName: String, mimeType: String) {
        runCatching { Base64.decode(base64, Base64.DEFAULT) }
            .onSuccess { state.onSaveFileRequest?.invoke(it, fileName, mimeType) }
            .onFailure { Log.e(TAG, "Unable to decode WebUI download", it) }
    }

    companion object {
        private const val TAG = "ModuleWebUIDownload"
    }
}

internal class ModuleWebUIFileOutputStreamInterface {
    private val streams = ConcurrentHashMap<String, BufferedOutputStream>()

    @JavascriptInterface
    fun open(path: String, append: Boolean): String = runCatching {
        val stream = BufferedOutputStream(
            SuFileOutputStream.open(SuFile(path), append),
            64 * 1024,
        )
        UUID.randomUUID().toString().also { streams[it] = stream }
    }.getOrElse { "" }

    @JavascriptInterface
    fun open(path: String): String = open(path, false)

    @JavascriptInterface
    fun writeByte(id: String, value: Int): Boolean = withStream(id) { it.write(value) }

    @JavascriptInterface
    fun write(id: String, base64: String): Boolean = withStream(id) {
        it.write(Base64.decode(base64, Base64.NO_WRAP))
    }

    @JavascriptInterface
    fun flush(id: String): Boolean = withStream(id) { it.flush() }

    @JavascriptInterface
    fun close(id: String): Boolean {
        val stream = streams.remove(id) ?: return false
        return runCatching { synchronized(stream) { stream.close() } }.isSuccess
    }

    fun closeAll() {
        streams.forEach { (id, stream) ->
            runCatching { synchronized(stream) { stream.close() } }
            streams.remove(id, stream)
        }
    }

    private inline fun withStream(id: String, action: (BufferedOutputStream) -> Unit): Boolean {
        val stream = streams[id] ?: return false
        return runCatching { synchronized(stream) { action(stream) } }.isSuccess
    }
}