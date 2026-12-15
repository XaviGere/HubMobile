package com.modularhub.app.core

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import io.flutter.embedding.android.FlutterActivity
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

class CoreChannels(
    private val activity: FlutterActivity,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler, ServiceConnection {
    private val methodChannel = MethodChannel(messenger, METHOD_CHANNEL)
    private val eventChannel = EventChannel(messenger, EVENT_CHANNEL)
    private val pendingLock = Any()
    private val pendingCalls = mutableListOf<PendingCall>()
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "core-channel-io")
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var service: HubCoreService? = null
    private var bound = false

    fun start() {
        methodChannel.setMethodCallHandler(this)
        eventChannel.setStreamHandler(this)
        requestNotificationPermissionOnce()
        bindCore()
    }

    fun dispose() {
        methodChannel.setMethodCallHandler(null)
        eventChannel.setStreamHandler(null)
        CoreEventCenter.setSink(null)
        val pending = synchronized(pendingLock) {
            val copy = pendingCalls.toList()
            pendingCalls.clear()
            copy
        }
        for (pendingCall in pending) {
            pendingCall.result.error("channel_disposed", "El canal nativo fue cerrado", null)
        }
        if (bound) {
            try {
                activity.unbindService(this)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "El core ya no estaba enlazado", e)
            }
            bound = false
        }
        ioExecutor.shutdown()
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "startScript" -> {
                if (!ensureCoreStarted(result)) return
                withService(call, result) { core ->
                    startScript(core, call, result)
                }
            }
            "stopScript" -> withService(call, result) { core ->
                stopScript(core, call, result)
            }
            "listProcesses" -> withService(call, result) { core ->
                listProcesses(core, result)
            }
            "listCatalog" -> withService(call, result) { core ->
                listCatalog(core, result)
            }
            "installPackage" -> withService(call, result) { core ->
                installPackage(core, call, result)
            }
            "uninstallPackage" -> withService(call, result) { core ->
                uninstallPackage(core, call, result)
            }
            "listInstalledApps" -> withService(call, result) { core ->
                listInstalledApps(core, result)
            }
            "clearPackageData" -> withService(call, result) { core ->
                clearPackageData(core, call, result)
            }
            "checkHubUpdate" -> withService(call, result) { core ->
                checkHubUpdate(core, result)
            }
            "downloadAndInstallHubUpdate" -> withService(call, result) { core ->
                downloadAndInstallHubUpdate(core, result)
            }
            "openMiniApp" -> openMiniApp(call, result)
            "shutdownHub" -> withService(call, result) { core ->
                core.shutdownHub()
                result.success(true)
            }
            "getKeepAliveEnabled" -> withService(call, result) { core ->
                result.success(core.isKeepAliveEnabled())
            }
            "setKeepAliveEnabled" -> withService(call, result) { core ->
                val enabled = call.argument<Boolean>("enabled") ?: false
                core.setKeepAliveEnabled(enabled)
                result.success(true)
            }
            "getTelemetry" -> withService(call, result) { core ->
                result.success(core.watchdog().snapshot())
            }
            "getWatchdogSettings" -> withService(call, result) { core ->
                result.success(core.hubSettings().exportGlobalSettings())
            }
            "setWatchdogSettings" -> withService(call, result) { core ->
                val args = call.arguments as? Map<String, Any?>
                if (args != null) {
                    core.hubSettings().applyGlobalSettings(args)
                    core.reevaluateLifecycle()
                }
                result.success(true)
            }
            "calibrateBaseline" -> withService(call, result) { core ->
                result.success(core.watchdog().calibrateBaseline())
            }
            "getModuleConfig" -> withService(call, result) { core ->
                val moduleId = call.argument<String>("moduleId").orEmpty()
                result.success(configToMap(core.hubSettings().getModuleConfig(moduleId)))
            }
            "setModuleConfig" -> withService(call, result) { core ->
                val moduleId = call.argument<String>("moduleId").orEmpty()
                val config = call.argument<Map<String, Any?>>("config").orEmpty()
                if (moduleId.isNotBlank()) {
                    core.hubSettings().setModuleConfig(moduleId, org.json.JSONObject(config))
                    core.reevaluateLifecycle()
                }
                result.success(true)
            }
            else -> result.notImplemented()
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        CoreEventCenter.setSink(events)
    }

    override fun onCancel(arguments: Any?) {
        CoreEventCenter.setSink(null)
    }

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        val local = binder as? HubCoreService.LocalBinder
        if (local == null) {
            Log.e(TAG, "Binder local del core inválido")
            return
        }
        service = local.service
        bound = true
        flushPendingCalls()
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        service = null
        bound = false
        if (synchronized(pendingLock) { pendingCalls.isNotEmpty() }) {
            bindCore()
        }
    }

    private fun startScript(core: HubCoreService, call: MethodCall, result: MethodChannel.Result) {
        val moduleId = call.argument<String>("moduleId")
        if (moduleId.isNullOrBlank()) {
            result.error("invalid_args", "moduleId es obligatorio", null)
            return
        }
        val argsJson = call.argument<String>("argsJson") ?: "{}"
        try {
            result.success(core.startScript(moduleId, argsJson))
        } catch (e: Exception) {
            result.error("start_failed", e.message ?: e.javaClass.simpleName, null)
        }
    }

    private fun stopScript(core: HubCoreService, call: MethodCall, result: MethodChannel.Result) {
        val pid = call.argument<Int>("pid")
        if (pid == null) {
            result.error("invalid_args", "pid es obligatorio", null)
            return
        }
        result.success(core.stopScript(pid))
    }

    private fun listProcesses(core: HubCoreService, result: MethodChannel.Result) {
        val now = System.currentTimeMillis()
        result.success(
            core.listProcesses().map { process ->
                mapOf(
                    "pid" to process.pid,
                    "moduleId" to process.moduleId,
                    "kind" to process.kind.name,
                    "state" to process.state.name,
                    "startedAt" to process.startedAt,
                    "uptimeMs" to (now - process.startedAt).coerceAtLeast(0),
                    "permissions" to process.permissions.toList(),
                )
            },
        )
    }

    private fun listCatalog(core: HubCoreService, result: MethodChannel.Result) {
        runCoreIo(result, "catalog_failed") {
            core.listCatalogPackages().map { state ->
                mapOf<String, Any?>(
                    "id" to state.entry.id,
                    "name" to state.entry.name,
                    "type" to state.entry.type,
                    "version" to state.entry.version,
                    "description" to state.entry.description,
                    "sizeBytes" to state.entry.sizeBytes,
                    "sha256" to state.entry.sha256,
                    "file" to state.entry.file,
                    "preinstall" to state.entry.preinstall,
                    "installedVersion" to state.installed?.version,
                    "installedSha256" to state.installed?.sha256,
                    "shaVerified" to state.shaVerified,
                )
            }
        }
    }

    private fun installPackage(core: HubCoreService, call: MethodCall, result: MethodChannel.Result) {
        val moduleId = call.argument<String>("moduleId")
        if (moduleId.isNullOrBlank()) {
            result.error("invalid_args", "moduleId es obligatorio", null)
            return
        }
        runCoreIo(result, "install_failed") {
            core.installPackage(moduleId)
            true
        }
    }

    private fun uninstallPackage(core: HubCoreService, call: MethodCall, result: MethodChannel.Result) {
        val moduleId = call.argument<String>("moduleId")
        if (moduleId.isNullOrBlank()) {
            result.error("invalid_args", "moduleId es obligatorio", null)
            return
        }
        val deleteData = call.argument<Boolean>("deleteData") ?: false
        runCoreIo(result, "uninstall_failed") {
            core.uninstallPackage(moduleId, deleteData)
            true
        }
    }

    private fun listInstalledApps(core: HubCoreService, result: MethodChannel.Result) {
        runCoreIo(result, "installed_apps_failed") {
            core.listInstalledMiniApps()
        }
    }

    private fun clearPackageData(core: HubCoreService, call: MethodCall, result: MethodChannel.Result) {
        val moduleId = call.argument<String>("moduleId")
        if (moduleId.isNullOrBlank()) {
            result.error("invalid_args", "moduleId es obligatorio", null)
            return
        }
        runCoreIo(result, "clear_data_failed") {
            core.clearPackageData(moduleId)
            true
        }
    }

    private fun checkHubUpdate(core: HubCoreService, result: MethodChannel.Result) {
        runCoreIo(result, "update_check_failed") {
            core.checkHubUpdate()
        }
    }

    private fun downloadAndInstallHubUpdate(core: HubCoreService, result: MethodChannel.Result) {
        runCoreIo(result, "update_install_failed") {
            core.downloadAndInstallHubUpdate()
        }
    }

    private fun openMiniApp(call: MethodCall, result: MethodChannel.Result) {
        val moduleId = call.argument<String>("moduleId")
        if (moduleId.isNullOrBlank()) {
            result.error("invalid_args", "moduleId es obligatorio", null)
            return
        }
        if (!ensureCoreStarted(result)) return
        try {
            activity.startActivity(MiniAppActivity.createIntent(activity, moduleId))
            result.success(true)
        } catch (e: Exception) {
            result.error("open_miniapp_failed", e.message ?: e.javaClass.simpleName, null)
        }
    }

    private fun runCoreIo(
        result: MethodChannel.Result,
        errorCode: String,
        block: () -> Any?,
    ) {
        ioExecutor.execute {
            try {
                val value = block()
                mainHandler.post { result.success(value) }
            } catch (e: Exception) {
                val message = e.message ?: e.javaClass.simpleName
                mainHandler.post { result.error(errorCode, message, null) }
            }
        }
    }

    private fun withService(
        call: MethodCall,
        result: MethodChannel.Result,
        block: (HubCoreService) -> Unit,
    ) {
        val local = service
        if (local != null) {
            block(local)
            return
        }
        synchronized(pendingLock) {
            pendingCalls.add(PendingCall(call, result))
        }
        bindCore()
    }

    private fun flushPendingCalls() {
        val pending = synchronized(pendingLock) {
            val copy = pendingCalls.toList()
            pendingCalls.clear()
            copy
        }
        for (pendingCall in pending) {
            onMethodCall(pendingCall.call, pendingCall.result)
        }
    }

    private fun bindCore() {
        if (bound) return
        val intent = Intent(activity, HubCoreService::class.java)
        bound = activity.bindService(intent, this, Context.BIND_AUTO_CREATE)
        if (!bound) {
            Log.e(TAG, "No se pudo enlazar HubCoreService")
        }
    }

    private fun ensureCoreStarted(result: MethodChannel.Result): Boolean {
        return try {
            val intent = Intent(activity, HubCoreService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activity.startForegroundService(intent)
            } else {
                activity.startService(intent)
            }
            true
        } catch (e: Exception) {
            result.error("service_start_failed", e.message ?: e.javaClass.simpleName, null)
            false
        }
    }

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            return
        }
        val prefs = activity.getPreferences(Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIFICATIONS_REQUESTED, false)) return
        prefs.edit().putBoolean(KEY_NOTIFICATIONS_REQUESTED, true).apply()
        activity.requestPermissions(
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            REQUEST_POST_NOTIFICATIONS,
        )
    }

    private data class PendingCall(
        val call: MethodCall,
        val result: MethodChannel.Result,
    )

    private fun configToMap(config: org.json.JSONObject): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>()
        val keys = config.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = config.opt(key)
            map[key] = if (value === org.json.JSONObject.NULL) null else value
        }
        return map
    }

    companion object {
        private const val TAG = "CoreChannels"
        private const val METHOD_CHANNEL = "com.modularhub.app/core"
        private const val EVENT_CHANNEL = "com.modularhub.app/events"
        private const val KEY_NOTIFICATIONS_REQUESTED = "post_notifications_requested"
        private const val REQUEST_POST_NOTIFICATIONS = 4101
    }
}
