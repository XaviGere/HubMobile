package com.modularhub.app.core

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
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
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.modularhub.app.modules.NetworkHostMatcher
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    private var backgroundEnabled = false
    private val locationPermissionLock = Any()
    private var locationPermissionLatch: CountDownLatch? = null

    @Volatile
    private var jsReplyProxy: JavaScriptReplyProxy? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        moduleId = intent.getStringExtra(EXTRA_MODULE_ID)
        if (moduleId.isNullOrBlank()) {
            Log.w(TAG, "Mini-App rechazada: moduleId vacío")
            finish()
            return
        }
        registerLiveActivity(moduleId.orEmpty())
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.rgb(0x0F, 0x11, 0x15))
        rootLayout = root
        setContentView(root)
        enterFullscreen()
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
                        backgroundEnabled = session.background
                        service.registerLocationPermissionGateway(
                            session.pid,
                            object : LocationPermissionGateway {
                                override fun requestLocationPermission(): Boolean {
                                    return requestLocationPermissionBlocking()
                                }
                            },
                        )
                        updateTaskDescription(session)
                        configureWebView(session)
                    } else {
                        service.closeMiniAppSession(session.pid)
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

    override fun onBackPressed() {
        if (backgroundEnabled) {
            if (!moveTaskToBack(true)) {
                finishAndRemoveTask()
            }
        } else {
            finishAndRemoveTask()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LOCATION_PERMISSION) {
            synchronized(locationPermissionLock) {
                locationPermissionLatch?.countDown()
                locationPermissionLatch = null
            }
        }
    }

    private fun hasAndroidLocationPermission(): Boolean {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED
    }

    private fun requestLocationPermissionBlocking(): Boolean {
        if (hasAndroidLocationPermission()) return true
        val id = moduleId.orEmpty()
        val preferences = getSharedPreferences(RUNTIME_PERMISSION_PREFS, MODE_PRIVATE)
        val askedKey = "location_requested_$id"
        val latch: CountDownLatch
        synchronized(locationPermissionLock) {
            if (hasAndroidLocationPermission()) return true
            if (preferences.getBoolean(askedKey, false)) return false
            preferences.edit().putBoolean(askedKey, true).apply()
            latch = CountDownLatch(1)
            locationPermissionLatch = latch
        }
        mainHandler.post {
            try {
                requestPermissions(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    ),
                    REQUEST_LOCATION_PERMISSION,
                )
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo solicitar el permiso de ubicación", e)
                completeLocationPermissionRequest()
            }
        }
        val completed = latch.await(LOCATION_PERMISSION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!completed) {
            completeLocationPermissionRequest()
        }
        return hasAndroidLocationPermission()
    }

    private fun completeLocationPermissionRequest() {
        synchronized(locationPermissionLock) {
            locationPermissionLatch?.countDown()
            locationPermissionLatch = null
        }
    }

    override fun onDestroy() {
        moduleId?.let { unregisterLiveActivity(it) }
        completeLocationPermissionRequest()
        val pid = sessionPid
        if (pid != null) {
            core?.unregisterBusListener(pid)
            core?.closeMiniAppSession(pid)
            sessionPid = null
        }
        jsReplyProxy = null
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

    @Suppress("DEPRECATION")
    private fun updateTaskDescription(session: MiniAppSession) {
        val iconFile = File(session.moduleDir, "icon.png")
        val icon = if (iconFile.isFile) {
            BitmapFactory.decodeFile(iconFile.absolutePath)
        } else {
            null
        }
        val description = if (icon != null) {
            ActivityManager.TaskDescription(session.name, icon)
        } else {
            ActivityManager.TaskDescription(session.name)
        }
        setTaskDescription(description)
    }

    private fun configureWebView(session: MiniAppSession) {
        val root = rootLayout ?: return
        val service = core
        if (service == null) {
            finish()
            return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            Log.e(TAG, "Mini-App rechazada: el WebView del sistema no soporta el puente seguro")
            finish()
            return
        }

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
        view.webViewClient = MiniAppWebViewClient(
            origin = origin,
            host = host,
            networkAllowed = networkAllowed,
            networkHosts = session.networkHosts,
            assetLoader = assetLoader,
        ) { uri ->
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
        installHubBridge(view, session, host, origin, service)
        view.loadUrl("$origin/${session.entrypoint}")
    }

    private fun installHubBridge(
        view: WebView,
        session: MiniAppSession,
        host: String,
        origin: String,
        service: HubCoreService,
    ) {
        val allowedOrigins = setOf(origin)
        val bridge = MiniAppBridge(session.pid, service::dispatchRequest)
        WebViewCompat.addWebMessageListener(view, "__HubNative", allowedOrigins) { _, message, sourceOrigin, isMainFrame, replyProxy ->
            if (isTrustedOrigin(sourceOrigin, host)) {
                if (isMainFrame) {
                    jsReplyProxy = replyProxy
                }
                val data = message.data ?: "null"
                ioExecutor.execute {
                    val response = bridge.handleMessage(data)
                    mainHandler.post { replyProxy.postMessage(response) }
                }
            }
        }
        WebViewCompat.addDocumentStartJavaScript(view, HUB_SHIM, allowedOrigins)
        service.registerBusListener(session.pid) { event ->
            val busMessage = JSONObject()
                .put("type", "hub.bus")
                .put("topic", event.topic)
                .put("payload", event.payload ?: JSONObject.NULL)
                .put("sourcePid", event.sourcePid)
                .put("ts", event.tsMillis)
                .toString()
            mainHandler.post { jsReplyProxy?.postMessage(busMessage) }
        }
    }

    private fun isTrustedOrigin(uri: Uri, host: String): Boolean {
        val port = uri.port
        return uri.scheme == "https" &&
            uri.host.equals(host, ignoreCase = true) &&
            (port == -1 || port == 443)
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
        private val networkHosts: List<String>,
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
            if (uri.scheme == "http" || uri.scheme == "https") {
                if (!networkAllowed) {
                    logBlockedHost(uri)
                    return errorResponse(403, "Blocked by module origin policy")
                }
                if (NetworkHostMatcher.isRequestAllowed(networkHosts, uri.scheme, uri.host)) {
                    return null
                }
                logBlockedHost(uri)
                return errorResponse(403, "Blocked by module network allowlist")
            }
            Log.w(TAG, "Subrecurso bloqueado por esquema no permitido: ${uri.scheme.orEmpty()}")
            return errorResponse(403, "Blocked scheme")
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

        private fun logBlockedHost(uri: Uri) {
            Log.w(TAG, "Subrecurso bloqueado por política de red: ${uri.host?.lowercase() ?: "sin-host"}")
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
            if (decoded.contains('\u0000')) return null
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

    private fun registerLiveActivity(moduleId: String) {
        val activities = liveActivities.getOrPut(moduleId) { mutableSetOf() }
        synchronized(activities) {
            activities.removeAll { it.get() == null || it.get() == this }
            activities.add(WeakReference(this))
        }
    }

    private fun unregisterLiveActivity(moduleId: String) {
        val activities = liveActivities[moduleId] ?: return
        synchronized(activities) {
            activities.removeAll { it.get() == null || it.get() == this }
            if (activities.isEmpty()) {
                liveActivities.remove(moduleId, activities)
            }
        }
    }

    companion object {
        private const val TAG = "MiniAppActivity"
        private const val JS_TAG = "MiniAppJS"
        private const val EXTRA_MODULE_ID = "com.modularhub.app.extra.MODULE_ID"
        private const val REQUEST_LOCATION_PERMISSION = 4101
        private const val LOCATION_PERMISSION_TIMEOUT_MS = 20_000L
        private const val RUNTIME_PERMISSION_PREFS = "miniapp_runtime_permissions"

        private val HUB_SHIM = """
(function () {
  if (window.Hub) return;
  var nativeBridge = window.__HubNative;
  if (!nativeBridge) {
    console.error('Hub native bridge unavailable');
    return;
  }
  var pending = new Map();
  var busHandlers = new Map();
  var nextId = 1;

  function normalizeParams(params) {
    return params === undefined || params === null ? {} : params;
  }

  function call(method, params) {
    return new Promise(function (resolve, reject) {
      var id = 'hub-' + nextId++;
      pending.set(id, { resolve: resolve, reject: reject });
      try {
        nativeBridge.postMessage(JSON.stringify({
          jsonrpc: '2.0',
          id: id,
          method: method,
          params: normalizeParams(params)
        }));
      } catch (error) {
        pending.delete(id);
        reject(error);
      }
    });
  }

  function removeBusCallback(topic, callback) {
    var callbacks = busHandlers.get(topic);
    if (!callbacks) return;
    var index = callbacks.indexOf(callback);
    if (index >= 0) callbacks.splice(index, 1);
    if (callbacks.length === 0) busHandlers.delete(topic);
  }

  nativeBridge.onmessage = function (event) {
    var message;
    try {
      message = JSON.parse(event.data);
    } catch (error) {
      console.error('Hub bridge received invalid JSON');
      return;
    }
    if (message && message.type === 'hub.bus') {
      var callbacks = busHandlers.get(message.topic) || [];
      callbacks.slice().forEach(function (callback) {
        try {
          callback(message.payload, message);
        } catch (listenerError) {
          console.error('Hub bus listener error', listenerError);
        }
      });
      return;
    }
    if (!message || message.id === undefined || message.id === null) return;
    var key = String(message.id);
    var entry = pending.get(key);
    if (!entry) return;
    pending.delete(key);
    if (message.error) {
      var error = new Error(message.error.message || 'Hub error');
      error.code = message.error.code;
      entry.reject(error);
    } else {
      entry.resolve(message.result);
    }
  };

  function busOn(topic, callback) {
    if (typeof topic !== 'string' || !topic) {
      return Promise.reject(new Error('topic must be a non-empty string'));
    }
    if (typeof callback !== 'function') {
      return Promise.reject(new Error('callback must be a function'));
    }
    var callbacks = busHandlers.get(topic);
    if (!callbacks) {
      callbacks = [];
      busHandlers.set(topic, callbacks);
    }
    callbacks.push(callback);
    return call('bus.subscribe', { topic: topic }).then(function () {
      return function unsubscribe() {
        removeBusCallback(topic, callback);
      };
    }, function (error) {
      removeBusCallback(topic, callback);
      throw error;
    });
  }

  var hubApi = Object.freeze({
    call: call,
    kv: Object.freeze({
      get: function (key) { return call('kv.get', { key: key }); },
      set: function (key, value) { return call('kv.set', { key: key, value: value }); },
      'delete': function (key) { return call('kv.delete', { key: key }); },
      list: function () { return call('kv.list', {}); }
    }),
    sys: Object.freeze({
      telemetry: function () { return call('sys.telemetry', {}); },
      notify: function (options) { return call('sys.notify', options || {}); },
      location: function () { return call('sys.location', {}); }
    }),
    bus: Object.freeze({
      publish: function (topic, payload) { return call('bus.publish', { topic: topic, payload: payload }); },
      on: busOn
    }),
    worker: Object.freeze({
      runScript: function (scriptId, args) { return call('worker.runScript', { script_id: scriptId, args: args || {} }); }
    })
  });

  Object.defineProperty(window, 'Hub', {
    value: hubApi,
    configurable: false,
    enumerable: true,
    writable: false
  });
})();
        """.trimIndent()

        private val liveActivities = ConcurrentHashMap<String, MutableSet<WeakReference<MiniAppActivity>>>()

        fun closeTasksForModule(moduleId: String) {
            val activities = liveActivities[moduleId] ?: return
            closeActivitySet(activities)
        }

        fun closeAll() {
            val snapshot = mutableListOf<MutableSet<WeakReference<MiniAppActivity>>>()
            synchronized(liveActivities) {
                snapshot.addAll(liveActivities.values)
            }
            for (activities in snapshot) {
                closeActivitySet(activities)
            }
        }

        private fun closeActivitySet(activities: MutableSet<WeakReference<MiniAppActivity>>) {
            val targets = synchronized(activities) {
                activities.mapNotNull { it.get() }
            }
            for (activity in targets) {
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        activity.finishAndRemoveTask()
                    }
                }
            }
        }

        /** Devuelve algún WebView vivo de mini-app, si existe (para clearCache). */
        fun anyActiveWebView(): WebView? {
            val snapshot = mutableListOf<MutableSet<WeakReference<MiniAppActivity>>>()
            synchronized(liveActivities) {
                snapshot.addAll(liveActivities.values)
            }
            for (activities in snapshot) {
                val targets = synchronized(activities) {
                    activities.mapNotNull { it.get() }
                }
                for (activity in targets) {
                    val view = activity.webView
                    if (view != null && !activity.isFinishing && !activity.isDestroyed) {
                        return view
                    }
                }
            }
            return null
        }

        fun createIntent(context: Context, moduleId: String): Intent {
            return Intent(context, MiniAppActivity::class.java)
                .putExtra(EXTRA_MODULE_ID, moduleId)
                .setData(Uri.parse("hubapp://$moduleId"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
        }
    }
}
