package com.modularhub.app.core

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors

class MiniAppActivity : Activity(), ServiceConnection {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "miniapp-open")
    }
    private var rootLayout: FrameLayout? = null
    private var webView: WebView? = null
    private var core: HubCoreService? = null
    private var bound = false
    private var sessionPid: Int? = null
    private var moduleId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        moduleId = intent.getStringExtra(EXTRA_MODULE_ID)
        if (moduleId.isNullOrBlank()) {
            Log.w(TAG, "Mini-App rechazada: moduleId vacío")
            finish()
            return
        }
        enterFullscreen()
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.rgb(0x0F, 0x11, 0x15))
        rootLayout = root
        setContentView(root)
        bound = bindService(Intent(this, HubCoreService::class.java), this, Context.BIND_AUTO_CREATE)
        if (!bound) {
            Log.e(TAG, "Mini-App rechazada: no se pudo enlazar HubCoreService")
            finish()
        }
    }

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        val service = (binder as? HubCoreService.LocalBinder)?.service
        val id = moduleId
        if (service == null || id == null) {
            finish()
            return
        }
        core = service
        ioExecutor.execute {
            try {
                val session = service.openMiniAppSession(id)
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) {
                        sessionPid = session.pid
                        configureWebView(session)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Mini-App '$id' rechazada: ${e.message}")
                mainHandler.post { finish() }
            }
        }
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        core = null
        bound = false
    }

    override fun onDestroy() {
        val pid = sessionPid
        if (pid != null) {
            core?.closeMiniAppSession(pid)
            sessionPid = null
        }
        webView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        webView = null
        if (bound) {
            try {
                unbindService(this)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "El core ya no estaba enlazado", e)
            }
            bound = false
        }
        ioExecutor.shutdownNow()
        rootLayout = null
        super.onDestroy()
    }

    private fun configureWebView(session: MiniAppSession) {
        val root = rootLayout ?: return
        val view = WebView(this)
        webView = view
        root.removeAllViews()
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val host = "${session.moduleId}.modules.hub.local"
        val origin = "https://$host"
        val networkAllowed = "network" in session.permissions
        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain(host)
            .addPathHandler("/", ModuleFilePathHandler(File(session.moduleDir)))
            .build()

        view.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            javaScriptEnabled = true
            domStorageEnabled = true
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        view.webViewClient = MiniAppWebViewClient(origin, host, networkAllowed, assetLoader) { uri ->
            openExternal(uri)
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                Log.d(
                    JS_TAG,
                    "${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})",
                )
                return true
            }
        }
        view.loadUrl("$origin/${session.entrypoint}")
    }

    private fun openExternal(uri: Uri) {
        if (uri.scheme != "http" && uri.scheme != "https") return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No hay navegador del sistema para abrir $uri")
        }
    }

    private fun enterFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    private class MiniAppWebViewClient(
        private val origin: String,
        private val host: String,
        private val networkAllowed: Boolean,
        private val assetLoader: WebViewAssetLoader,
        private val externalOpener: (Uri) -> Unit,
    ) : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? {
            val uri = request.url
            if (isOwnOrigin(uri)) {
                return assetLoader.shouldInterceptRequest(uri) ?: errorResponse(404, "Not Found")
            }
            if (!networkAllowed && (uri.scheme == "http" || uri.scheme == "https")) {
                return errorResponse(403, "Blocked by module origin policy")
            }
            return if (uri.scheme == "http" || uri.scheme == "https") null else errorResponse(403, "Blocked scheme")
        }

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val uri = request.url
            if (isOwnOrigin(uri)) return false
            if (networkAllowed && (uri.scheme == "http" || uri.scheme == "https")) {
                externalOpener(uri)
            } else {
                Log.w(TAG, "Navegación bloqueada fuera del origen de la Mini-App: $uri")
            }
            return true
        }

        private fun isOwnOrigin(uri: Uri): Boolean {
            val port = uri.port
            return uri.scheme == "https" &&
                uri.host.equals(host, ignoreCase = true) &&
                (port == -1 || port == 443) &&
                origin.startsWith("https://")
        }

        private fun errorResponse(statusCode: Int, reason: String): WebResourceResponse {
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                statusCode,
                reason,
                emptyMap(),
                ByteArrayInputStream(ByteArray(0)),
            )
        }
    }

    private class ModuleFilePathHandler(
        moduleDir: File,
    ) : WebViewAssetLoader.PathHandler {
        private val root = moduleDir.canonicalFile
        private val rootPrefix = root.path + File.separator

        override fun handle(path: String): WebResourceResponse? {
            val decoded = try {
                Uri.decode(path)
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (!decoded.startsWith("/") || decoded.contains('\u0000')) return null
            val relative = decoded.removePrefix("/")
            if (relative.isEmpty()) return null
            val candidate = try {
                File(root, relative.replace('/', File.separatorChar)).canonicalFile
            } catch (e: SecurityException) {
                return null
            }
            if (!candidate.path.startsWith(rootPrefix) || !candidate.isFile) return null
            return WebResourceResponse(
                mimeTypeFor(candidate.name),
                if (isTextMime(candidate.name)) "utf-8" else null,
                FileInputStream(candidate),
            )
        }

        private fun isTextMime(name: String): Boolean {
            val extension = name.substringAfterLast('.', "").lowercase()
            return extension in setOf("html", "css", "js", "mjs", "json", "txt", "svg", "xml")
        }

        private fun mimeTypeFor(name: String): String {
            return when (name.substringAfterLast('.', "").lowercase()) {
                "html" -> "text/html"
                "css" -> "text/css"
                "js", "mjs" -> "application/javascript"
                "json" -> "application/json"
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "svg" -> "image/svg+xml"
                "ico" -> "image/x-icon"
                "wasm" -> "application/wasm"
                "woff" -> "font/woff"
                "woff2" -> "font/woff2"
                "xml" -> "application/xml"
                else -> "application/octet-stream"
            }
        }
    }

    companion object {
        private const val TAG = "MiniAppActivity"
        private const val JS_TAG = "MiniAppJS"
        private const val EXTRA_MODULE_ID = "com.modularhub.app.extra.MODULE_ID"

        fun createIntent(context: Context, moduleId: String): Intent {
            return Intent(context, MiniAppActivity::class.java)
                .putExtra(EXTRA_MODULE_ID, moduleId)
        }
    }
}
