package com.modularhub.app.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.RemoteException
import android.util.Log
import com.modularhub.app.R
import com.modularhub.app.ipc.ICoreCallback
import com.modularhub.app.ipc.IPythonWorker
import com.modularhub.app.modules.AssetCatalogSource
import com.modularhub.app.modules.CatalogPackageState
import com.modularhub.app.modules.FirstBootStateStore
import com.modularhub.app.modules.InstalledModule
import com.modularhub.app.modules.ModuleInstaller
import com.modularhub.app.modules.ModuleProcessController
import com.modularhub.app.modules.SQLiteKeyValueStore
import com.modularhub.app.modules.SQLiteModuleRegistry
import com.modularhub.app.worker.PythonWorkerService
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

data class MiniAppSession(
    val pid: Int,
    val moduleId: String,
    val name: String,
    val moduleDir: String,
    val entrypoint: String,
    val permissions: Set<String>,
    val background: Boolean,
    val networkHosts: List<String>,
)

class HubCoreService : Service() {
    private val bus = InMemoryBus()
    private val processTable = ProcessTable(bus)
    private val keyValueStore by lazy { SQLiteKeyValueStore(applicationContext) }
    private val dispatcher by lazy {
        SyscallDispatcher(
            processTable = processTable,
            bus = bus,
            telemetryProvider = AndroidTelemetryProvider(applicationContext),
            keyValueStore = keyValueStore,
            notificationGateway = AndroidNotificationGateway(applicationContext),
            scriptRunner = object : ScriptRunner {
                override fun runScript(scriptId: String, argsJson: String): Int {
                    return startScript(scriptId, argsJson)
                }
            },
            locationProvider = AndroidLocationProvider(applicationContext),
            locationPermissionGatewayForPid = { pid ->
                synchronized(locationPermissionGatewaysLock) { locationPermissionGateways[pid] }
            },
        )
    }
    private val moduleRegistry by lazy { SQLiteModuleRegistry(applicationContext) }
    private val firstBootStore by lazy {
        val preferences = applicationContext.getSharedPreferences(PREFS_CORE_STATE, MODE_PRIVATE)
        object : FirstBootStateStore {
            override fun isFirstBootCompleted(): Boolean {
                return preferences.getBoolean(KEY_PREINSTALLS_DONE, false)
            }

            override fun markFirstBootCompleted() {
                preferences.edit().putBoolean(KEY_PREINSTALLS_DONE, true).apply()
            }
        }
    }
    private val installer by lazy {
        ModuleInstaller(
            filesDir = applicationContext.filesDir,
            catalogSource = AssetCatalogSource(applicationContext),
            registry = moduleRegistry,
            processController = object : ModuleProcessController {
                override fun stopModuleProcesses(moduleId: String) {
                    stopActiveModuleProcesses(moduleId)
                }
            },
            dataCleaner = keyValueStore,
        )
    }
    private val hubUpdater by lazy { HubUpdater(applicationContext) }
    private val coreExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hub-core-io")
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingLock = Any()
    private val pendingScripts = mutableListOf<PendingScript>()
    private val locationPermissionGatewaysLock = Any()
    private val locationPermissionGateways = mutableMapOf<Int, LocationPermissionGateway>()

    private val workerLock = Any()
    private var worker: IPythonWorker? = null
    private var workerBinder: IBinder? = null
    private var workerBound = false
    private var shuttingDown = false
    private val localBinder = LocalBinder()

    private val coreCallback = object : ICoreCallback.Stub() {
        override fun onLog(pid: Int, level: String?, tsMillis: Long, msg: String?) {
            val moduleId = processTable.get(pid)?.moduleId.orEmpty()
            Log.d(TAG, "pid=$pid $level $msg")
            CoreEventCenter.emitLog(pid, moduleId, level.orEmpty(), tsMillis, msg.orEmpty())
        }

        override fun onState(pid: Int, state: String?, detail: String?) {
            val moduleId = processTable.get(pid)?.moduleId.orEmpty()
            Log.i(TAG, "pid=$pid state=$state detail=$detail")
            CoreEventCenter.emitState(pid, moduleId, state.orEmpty(), detail.orEmpty())
            if (!state.isNullOrBlank()) {
                publishScriptState(pid, state, detail.orEmpty())
            }
            val parsedState = state?.let {
                runCatching { ProcessState.valueOf(it) }.getOrNull()
            } ?: return
            processTable.updateState(pid, parsedState)
            if (parsedState == ProcessState.STOPPED || parsedState == ProcessState.CRASHED) {
                processTable.unregister(pid)
            }
        }

        override fun syscall(pid: Int, requestJson: String?): String {
            return dispatcher.handleRequest(pid, requestJson.orEmpty())
        }
    }

    private val workerDeathRecipient = IBinder.DeathRecipient {
        handleWorkerLost("binder died")
    }

    private val workerConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) {
                handleWorkerLost("empty worker binder")
                return
            }
            val remoteWorker = IPythonWorker.Stub.asInterface(binder)
            try {
                binder.linkToDeath(workerDeathRecipient, 0)
                remoteWorker.attach(coreCallback)
                synchronized(workerLock) {
                    worker = remoteWorker
                    workerBinder = binder
                    workerBound = true
                }
                flushPendingScripts(remoteWorker)
            } catch (e: RemoteException) {
                Log.e(TAG, "No se pudo adjuntar el worker de Python", e)
                handleWorkerLost("attach failed")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handleWorkerLost("service disconnected")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        coreExecutor.execute {
            hubUpdater.cleanCachedUpdates()
            installPreinstallsIfNeeded()
        }
        bindWorker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onDestroy() {
        shuttingDown = true
        coreExecutor.shutdownNow()
        synchronized(workerLock) {
            worker = null
            workerBinder = null
        }
        if (workerBound) {
            try {
                unbindService(workerConnection)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "El worker ya no estaba enlazado", e)
            }
            workerBound = false
        }
        super.onDestroy()
    }

    fun startScript(moduleId: String, argsJson: String = "{}"): Int {
        val prepared = installer.prepareScript(moduleId)
        val pid = processTable.register(
            moduleId = prepared.moduleId,
            kind = ProcessKind.SCRIPT,
            permissions = prepared.permissions,
        )
        startOrQueue(PendingScript(pid, prepared.moduleId, prepared.scriptPath, argsJson))
        return pid
    }

    fun stopScript(pid: Int): Boolean {
        val remote = synchronized(workerLock) { worker } ?: return false
        return try {
            remote.cancelScript(pid)
            mainHandler.postDelayed({
                if (processTable.get(pid)?.state == ProcessState.RUNNING) {
                    interruptScript(pid)
                }
            }, INTERRUPT_AFTER_MS)
            true
        } catch (e: RemoteException) {
            Log.e(TAG, "No se pudo cancelar el script $pid", e)
            false
        }
    }

    fun interruptScript(pid: Int): Boolean {
        val remote = synchronized(workerLock) { worker } ?: return false
        return try {
            remote.interruptScript(pid)
            true
        } catch (e: RemoteException) {
            Log.e(TAG, "No se pudo interrumpir el script $pid", e)
            false
        }
    }

    fun listProcesses(): List<ProcessEntry> = processTable.list()

    fun openMiniAppSession(moduleId: String): MiniAppSession {
        val prepared = installer.prepareMiniApp(moduleId)
        val pid = processTable.register(
            moduleId = prepared.moduleId,
            kind = ProcessKind.APP,
            permissions = prepared.permissions,
        )
        return MiniAppSession(
            pid = pid,
            moduleId = prepared.moduleId,
            name = prepared.name,
            moduleDir = prepared.moduleDir,
            entrypoint = prepared.entrypoint,
            permissions = prepared.permissions,
            background = prepared.background,
            networkHosts = prepared.networkHosts,
        )
    }

    fun closeMiniAppSession(pid: Int) {
        unregisterLocationPermissionGateway(pid)
        processTable.unregister(pid)
    }

    fun registerLocationPermissionGateway(pid: Int, gateway: LocationPermissionGateway) {
        synchronized(locationPermissionGatewaysLock) {
            locationPermissionGateways[pid] = gateway
        }
    }

    fun unregisterLocationPermissionGateway(pid: Int) {
        synchronized(locationPermissionGatewaysLock) {
            locationPermissionGateways.remove(pid)
        }
    }

    fun dispatchRequest(pid: Int, requestJson: String): String {
        return dispatcher.handleRequest(pid, requestJson)
    }

    fun registerBusListener(pid: Int, listener: BusEventListener) {
        bus.registerListener(pid, listener)
    }

    fun unregisterBusListener(pid: Int) {
        bus.unregisterListener(pid)
    }

    private fun publishScriptState(pid: Int, state: String, detail: String) {
        val payload = JSONObject()
            .put("pid", pid)
            .put("state", state)
            .put("detail", detail)
        bus.publish(pid, "sys.script.$pid.state", payload)
    }

    fun listCatalogPackages(): List<CatalogPackageState> = installer.listCatalog()

    fun listInstalledMiniApps(): List<Map<String, Any?>> {
        return moduleRegistry.list()
            .filter { it.type == "app" }
            .map { module ->
                val manifest = JSONObject(module.manifestJson)
                val rawPermissions = manifest.optJSONArray("permissions")
                val permissions = mutableListOf<String>()
                if (rawPermissions != null) {
                    for (index in 0 until rawPermissions.length()) {
                        (rawPermissions.opt(index) as? String)?.let { permissions.add(it) }
                    }
                }
                mapOf(
                    "id" to module.id,
                    "name" to manifest.optString("name"),
                    "type" to module.type,
                    "version" to module.version,
                    "description" to manifest.optString("description"),
                    "sha256" to module.sha256,
                    "installedAt" to module.installedAt,
                    "sizeBytes" to moduleDirectorySize(module.id),
                    "permissions" to permissions,
                )
            }
    }

    fun clearPackageData(moduleId: String) {
        installer.clearData(moduleId)
    }

    private fun moduleDirectorySize(moduleId: String): Long {
        val modulesRoot = File(applicationContext.filesDir, "modules").canonicalFile
        val moduleDir = File(modulesRoot, moduleId).canonicalFile
        val rootPrefix = modulesRoot.path + File.separator
        if (!moduleDir.path.startsWith(rootPrefix) || !moduleDir.isDirectory) return 0L
        return moduleDir.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
    }

    fun installPackage(moduleId: String): InstalledModule {
        val installed = installer.install(moduleId)
        CoreEventCenter.emitCatalogChanged(moduleId, "installed")
        return installed
    }

    fun uninstallPackage(moduleId: String, deleteData: Boolean = false) {
        installer.uninstall(moduleId, deleteData)
        CoreEventCenter.emitCatalogChanged(moduleId, "uninstalled")
    }

    fun checkHubUpdate(): Map<String, Any?> {
        return hubUpdater.checkForUpdate().toMap()
    }

    fun downloadAndInstallHubUpdate(): Map<String, Any?> {
        return hubUpdater.downloadAndInstall()
    }

    private fun installPreinstallsIfNeeded() {
        try {
            val installed = installer.installPreinstallsIfEmpty(firstBootStore)
            if (installed.isNotEmpty()) {
                Log.i(TAG, "Módulos preinstalados: ${installed.joinToString(",") { it.id }}")
                for (module in installed) {
                    CoreEventCenter.emitCatalogChanged(module.id, "installed")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "No se pudieron instalar los módulos preinstalados", e)
        }
    }

    private fun stopActiveModuleProcesses(moduleId: String) {
        val activeScripts = processTable.list().filter {
            it.moduleId == moduleId && it.kind == ProcessKind.SCRIPT && it.state == ProcessState.RUNNING
        }
        for (process in activeScripts) {
            stopScript(process.pid)
        }
        MiniAppActivity.closeTasksForModule(moduleId)
    }

    private fun startOrQueue(pending: PendingScript) {
        val remote = synchronized(workerLock) { worker }
        if (remote == null) {
            synchronized(pendingLock) { pendingScripts.add(pending) }
            bindWorker()
            return
        }
        try {
            remote.startScript(pending.pid, pending.moduleId, pending.scriptPath, pending.argsJson)
        } catch (e: RemoteException) {
            Log.e(TAG, "No se pudo iniciar el script ${pending.pid}", e)
            markStartFailed(pending.pid)
        }
    }

    private fun flushPendingScripts(remote: IPythonWorker) {
        val pending = synchronized(pendingLock) {
            val copy = pendingScripts.toList()
            pendingScripts.clear()
            copy
        }
        for (script in pending) {
            try {
                remote.startScript(script.pid, script.moduleId, script.scriptPath, script.argsJson)
            } catch (e: RemoteException) {
                Log.e(TAG, "No se pudo iniciar el script pendiente ${script.pid}", e)
                markStartFailed(script.pid)
            }
        }
    }

    private fun markStartFailed(pid: Int) {
        val moduleId = processTable.get(pid)?.moduleId.orEmpty()
        processTable.updateState(pid, ProcessState.CRASHED)
        CoreEventCenter.emitState(pid, moduleId, "CRASHED", "start failed")
        publishScriptState(pid, "CRASHED", "start failed")
        processTable.unregister(pid)
    }

    fun killWorker(): Boolean {
        val pid = try {
            synchronized(workerLock) { worker }?.processPid
        } catch (e: RemoteException) {
            Log.e(TAG, "No se pudo obtener el PID del worker", e)
            null
        } ?: return false
        Process.killProcess(pid)
        return true
    }

    private fun bindWorker() {
        if (shuttingDown) return
        synchronized(workerLock) {
            if (workerBound) return
        }
        val intent = Intent(this, PythonWorkerService::class.java)
        val bound = bindService(
            intent,
            workerConnection,
            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
        )
        synchronized(workerLock) {
            workerBound = bound
        }
        if (!bound) {
            Log.e(TAG, "bindService no pudo crear :python_worker")
        }
    }

    private fun handleWorkerLost(reason: String) {
        Log.w(TAG, "Worker de Python perdido: $reason")
        val crashed = processTable.markScriptsCrashed()
        for (entry in crashed) {
            CoreEventCenter.emitState(entry.pid, entry.moduleId, "CRASHED", reason)
            publishScriptState(entry.pid, "CRASHED", reason)
            processTable.unregister(entry.pid)
        }
        val shouldRebind = synchronized(workerLock) {
            val hadWorker = worker != null || workerBound
            worker = null
            workerBinder = null
            workerBound = false
            hadWorker && !shuttingDown
        }
        if (!shouldRebind) return
        try {
            unbindService(workerConnection)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "La conexión del worker ya estaba liberada", e)
        }
        bindWorker()
    }


    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Modular Hub activo")
            .setContentText("Ejecutando módulos locales")
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Modular Hub",
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    inner class LocalBinder : Binder() {
        val service: HubCoreService
            get() = this@HubCoreService
    }

    private data class PendingScript(
        val pid: Int,
        val moduleId: String,
        val scriptPath: String,
        val argsJson: String,
    )

    companion object {
        private const val TAG = "HubCoreService"
        private const val CHANNEL_ID = "hub_core"
        private const val NOTIFICATION_ID = 1001
        private const val INTERRUPT_AFTER_MS = 3_000L
        private const val PREFS_CORE_STATE = "hub_core_state"
        private const val KEY_PREINSTALLS_DONE = "preinstalls_first_boot_done"
    }
}
