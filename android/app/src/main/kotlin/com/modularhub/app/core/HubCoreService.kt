package com.modularhub.app.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import android.os.PowerManager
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
    private val watchdog by lazy {
        Watchdog(
            context = applicationContext,
            settings = settings,
            activeModulesProvider = { activeModuleThresholds() },
            workerPidProvider = { currentWorkerPid() },
            stopModuleScripts = { moduleId -> stopActiveModuleProcesses(moduleId) },
            closeMiniApp = { moduleId -> MiniAppActivity.closeTasksForModule(moduleId) },
            hardKillWorker = { killWorker() },
            isForegroundAlive = { foregroundActive },
        )
    }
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

    // ---- Ciclo de vida: el Hub duerme cuando no hay motivos (ARCHITECTURE §1) ----
    private val settings by lazy { HubSettings(applicationContext) }
    private val lifecycleLock = Any()
    private var foregroundActive = false
    private var shutdownScheduled = false
    private val backgroundAppNames = mutableMapOf<Int, String>()
    private val idleShutdownRunnable = Runnable { performIdleShutdown() }

    // ---- Config de ejecución: reinicios y WakeLock (ARCHITECTURE §2) ----
    private val restartLock = Any()
    private val restartCounts = mutableMapOf<String, Int>()
    private val userStoppedPids = mutableSetOf<Int>()
    private val wakeLockLock = Any()
    private var wakeLockHeld = false
    private val wakeLock by lazy {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "modularhub:scripts").apply {
            setReferenceCounted(false)
        }
    }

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
                handleScriptEnded(pid, parsedState)
                processTable.unregister(pid)
            }
            reevaluateLifecycle()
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
        // El worker NO se enlaza en frío: sólo se crea cuando hay scripts que correr.
        reevaluateLifecycle()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SHUTDOWN_HUB) {
            shutdownHub()
            return START_NOT_STICKY
        }
        // Android exige startForeground() tras startForegroundService(); entramos
        // en foreground siempre y la política decide si salir tras el período de gracia.
        startInForeground()
        reevaluateLifecycle()
        // Sin motivos para seguir vivo: Android no debe revivir el servicio solo.
        return if (hasActiveReasons()) START_STICKY else START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onUnbind(intent: Intent?): Boolean {
        // Todos los clientes (UI de Flutter y Mini-Apps) se desligaron:
        // si no hay motivos, empieza la cuenta atrás de apagado.
        reevaluateLifecycle()
        return false
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        reevaluateLifecycle()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        shuttingDown = true
        mainHandler.removeCallbacks(idleShutdownRunnable)
        watchdog.close()
        releaseWakeLockIfHeld()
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

    fun startScript(moduleId: String, argsJson: String = "{}", automatic: Boolean = false): Int {
        val prepared = installer.prepareScript(moduleId)
        val pid = processTable.register(
            moduleId = prepared.moduleId,
            kind = ProcessKind.SCRIPT,
            permissions = prepared.permissions,
        )
        if (!automatic) {
            // Arranque manual del usuario: resetea el contador de fallos consecutivos.
            synchronized(restartLock) { restartCounts.remove(moduleId) }
        }
        val configJson = settings.getModuleConfig(moduleId).toString()
        startOrQueue(PendingScript(pid, prepared.moduleId, prepared.scriptPath, argsJson, configJson))
        reevaluateLifecycle()
        return pid
    }

    fun stopScript(pid: Int): Boolean {
        val remote = synchronized(workerLock) { worker } ?: return false
        return try {
            synchronized(restartLock) { userStoppedPids.add(pid) }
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
        if (prepared.background) {
            synchronized(lifecycleLock) {
                backgroundAppNames[pid] = prepared.name
            }
        }
        reevaluateLifecycle()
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
        synchronized(lifecycleLock) {
            backgroundAppNames.remove(pid)
        }
        processTable.unregister(pid)
        reevaluateLifecycle()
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

    // ---- Política de reinicio de scripts (UI-SPEC §3.3 Config) ----

    /**
     * Aplica la política de reinicio cuando un script termina:
     * - "no": nunca relanza.
     * - "on-failure": relanza sólo tras CRASHED (o muerte del worker).
     * - "always": relanza siempre, salvo detención manual del usuario.
     * El contador de fallos consecutivos se resetea ante una parada limpia
     * o un arranque manual, y se limita por maxRetries.
     */
    private fun handleScriptEnded(pid: Int, state: ProcessState) {
        val entry = processTable.get(pid) ?: return
        val moduleId = entry.moduleId
        val userStopped = synchronized(restartLock) { userStoppedPids.remove(pid) }
        if (userStopped) return
        val config = settings.getModuleConfig(moduleId)
        val policy = config.optString("restartPolicy", "on-failure")
        val maxRetries = config.optInt("maxRetries", 3)
        if (state == ProcessState.STOPPED) {
            synchronized(restartLock) { restartCounts.remove(moduleId) }
            if (policy != "always") return
        } else if (policy == "no") {
            return
        }
        scheduleRestart(moduleId, policy, maxRetries)
    }

    /** Decide si un script que murió con el worker puede relanzarse, y cuenta el intento. */
    private fun restartEligibility(moduleId: String, policy: String, maxRetries: Int): Boolean {
        if (policy == "no") return false
        synchronized(restartLock) {
            val count = restartCounts[moduleId] ?: 0
            if (count >= maxRetries) return false
            restartCounts[moduleId] = count + 1
            return true
        }
    }

    private fun scheduleRestart(moduleId: String, policy: String, maxRetries: Int) {
        if (!restartEligibility(moduleId, policy, maxRetries)) {
            Log.w(TAG, "'$moduleId' agotó los reintentos ($maxRetries), no se relanza")
            return
        }
        val attempt = synchronized(restartLock) { restartCounts[moduleId] ?: 0 }
        Log.i(TAG, "Relanzando '$moduleId' por política '$policy' en ${RESTART_DELAY_MS} ms (intento $attempt/$maxRetries)")
        mainHandler.postDelayed({
            if (shuttingDown) return@postDelayed
            coreExecutor.execute {
                try {
                    startScript(moduleId, "{}", automatic = true)
                } catch (e: Exception) {
                    Log.e(TAG, "No se pudo relanzar '$moduleId'", e)
                }
            }
        }, RESTART_DELAY_MS)
    }

    // ---- WakeLock por script (UI-SPEC §3.3 Config) ----

    /**
     * Mantiene un PARTIAL_WAKE_LOCK mientras haya al menos un script RUNNING
     * con wakeLock activado en su config. Se libera en cuanto no queda ninguno
     * (incluye detención manual, crash y corte del Watchdog), en onDestroy y
     * cuenta con un timeout de seguridad por si el proceso queda colgado.
     */
    private fun reevaluateWakeLock() {
        val needed = processTable.list().any { entry ->
            entry.kind == ProcessKind.SCRIPT &&
                entry.state == ProcessState.RUNNING &&
                settings.getModuleConfig(entry.moduleId).optBoolean("wakeLock", false)
        }
        synchronized(wakeLockLock) {
            if (needed && !wakeLockHeld) {
                try {
                    wakeLock.acquire(WAKELOCK_TIMEOUT_MS)
                    wakeLockHeld = true
                    Log.i(TAG, "PARTIAL_WAKE_LOCK adquirido")
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo adquirir el WakeLock", e)
                }
            } else if (!needed && wakeLockHeld) {
                try {
                    wakeLock.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Error liberando el WakeLock", e)
                } finally {
                    wakeLockHeld = false
                    Log.i(TAG, "PARTIAL_WAKE_LOCK liberado")
                }
            }
        }
    }

    private fun releaseWakeLockIfHeld() {
        synchronized(wakeLockLock) {
            if (!wakeLockHeld) return
            try {
                wakeLock.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error liberando el WakeLock en cierre", e)
            } finally {
                wakeLockHeld = false
            }
        }
    }

    private fun startOrQueue(pending: PendingScript) {
        val remote = synchronized(workerLock) { worker }
        if (remote == null) {
            synchronized(pendingLock) { pendingScripts.add(pending) }
            bindWorker()
            return
        }
        try {
            remote.startScript(pending.pid, pending.moduleId, pending.scriptPath, pending.argsJson, pending.configJson)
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
                remote.startScript(script.pid, script.moduleId, script.scriptPath, script.argsJson, script.configJson)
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

    // ---- Política de ciclo de vida (ARCHITECTURE §1) ----

    data class LifecycleReasons(
        val runningScripts: Int,
        val backgroundApps: List<String>,
        val keepAlive: Boolean,
    ) {
        val any: Boolean
            get() = runningScripts > 0 || backgroundApps.isNotEmpty() || keepAlive

        fun describe(): String {
            val parts = mutableListOf<String>()
            if (runningScripts > 0) {
                parts.add(
                    if (runningScripts == 1) "1 script corriendo" else "$runningScripts scripts corriendo",
                )
            }
            if (backgroundApps.isNotEmpty()) {
                parts.add("${backgroundApps.joinToString(", ")} en segundo plano")
            }
            if (keepAlive) {
                parts.add("Modo siempre activo")
            }
            return if (parts.isEmpty()) "Sin módulos activos" else parts.joinToString(" · ")
        }
    }

    fun currentReasons(): LifecycleReasons {
        val runningScripts = processTable.list().count {
            it.kind == ProcessKind.SCRIPT && it.state == ProcessState.RUNNING
        } + synchronized(pendingLock) { pendingScripts.size }
        val apps = synchronized(lifecycleLock) { backgroundAppNames.values.toList() }
        return LifecycleReasons(runningScripts, apps, settings.keepAliveEnabled)
    }

    fun hasActiveReasons(): Boolean = currentReasons().any

    /**
     * Re-evalúa la política de ciclo de vida. Se llama ante cada cambio de estado
     * de procesos, apertura/cierre de mini-apps, unbind total, onTaskRemoved
     * y cambios del ajuste keep-alive.
     */
    fun reevaluateLifecycle() {
        mainHandler.post { evaluateLifecycleNow() }
    }

    private fun evaluateLifecycleNow() {
        if (shuttingDown) return
        watchdog.reevaluate(hasActiveModules())
        reevaluateWakeLock()
        val reasons = currentReasons()
        if (reasons.any) {
            mainHandler.removeCallbacks(idleShutdownRunnable)
            shutdownScheduled = false
            // Con motivos, el servicio debe estar iniciado (no sólo ligado) para
            // sobrevivir al cierre de la UI, y en foreground.
            if (!foregroundActive) {
                try {
                    startService(Intent(this, HubCoreService::class.java))
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo auto-iniciar el servicio", e)
                }
            }
            if (foregroundActive) {
                updateForegroundNotification(reasons.describe())
            }
        } else {
            terminateWorkerIfIdle()
            if (!shutdownScheduled) {
                shutdownScheduled = true
                mainHandler.postDelayed(idleShutdownRunnable, IDLE_GRACE_MS)
            }
        }
    }

    private fun performIdleShutdown() {
        shutdownScheduled = false
        if (shuttingDown) return
        if (hasActiveReasons()) {
            reevaluateLifecycle()
            return
        }
        Log.i(TAG, "Hub inactivo: deteniendo el servicio tras el período de gracia")
        terminateWorkerIfIdle()
        stopForeground(true)
        foregroundActive = false
        stopSelf()
    }

    /**
     * "Apagar Hub": mata todos los scripts, cierra las mini-apps abiertas,
     * termina el worker y detiene el servicio ignorando el ajuste keep-alive.
     */
    fun shutdownHub() {
        Log.i(TAG, "Apagar Hub solicitado")
        shuttingDown = true
        mainHandler.removeCallbacks(idleShutdownRunnable)
        coreExecutor.execute {
            val runningScripts = processTable.list().filter {
                it.kind == ProcessKind.SCRIPT && it.state == ProcessState.RUNNING
            }
            for (process in runningScripts) {
                stopScript(process.pid)
            }
        }
        MiniAppActivity.closeAll()
        killWorker()
        synchronized(workerLock) {
            worker = null
            workerBinder = null
        }
        try {
            if (workerBound) {
                unbindService(workerConnection)
                workerBound = false
            }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "El worker ya no estaba enlazado", e)
        }
        stopForeground(true)
        foregroundActive = false
        stopSelf()
    }

    /** Desenlaza y termina :python_worker cuando no quedan scripts vivos ni en cola. */
    private fun terminateWorkerIfIdle() {
        val pendingCount = synchronized(pendingLock) { pendingScripts.size }
        val runningScripts = processTable.list().count {
            it.kind == ProcessKind.SCRIPT && it.state == ProcessState.RUNNING
        }
        if (runningScripts > 0 || pendingCount > 0) return
        val workerPid = try {
            synchronized(workerLock) { worker }?.processPid
        } catch (e: RemoteException) {
            null
        }
        val wasBound = synchronized(workerLock) {
            val bound = workerBound || worker != null
            worker = null
            workerBinder = null
            workerBound = false
            bound
        }
        if (wasBound) {
            try {
                unbindService(workerConnection)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "El worker ya no estaba enlazado", e)
            }
        }
        if (workerPid != null && workerPid > 0) {
            Log.i(TAG, "Terminando :python_worker inactivo (pid $workerPid)")
            Process.killProcess(workerPid)
        }
    }

    fun isKeepAliveEnabled(): Boolean = settings.keepAliveEnabled

    fun setKeepAliveEnabled(enabled: Boolean) {
        settings.keepAliveEnabled = enabled
        reevaluateLifecycle()
    }

    fun hubSettings(): HubSettings = settings

    fun watchdog(): Watchdog = watchdog

    /** Módulos activos con sus umbrales efectivos (override del manifest/UI o global). */
    private fun activeModuleThresholds(): List<ModuleThresholdInput> {
        return processTable.list()
            .filter { it.state == ProcessState.RUNNING || it.kind == ProcessKind.APP }
            .map { entry ->
                val config = settings.getModuleConfig(entry.moduleId)
                val useGlobal = config.optBoolean("useGlobalThresholds", true)
                // Cadena de resolución: override de UI > thresholds del manifest > global.
                val manifestThresholds = runCatching {
                    val module = moduleRegistry.list().firstOrNull { it.id == entry.moduleId }
                    module?.let { JSONObject(it.manifestJson).optJSONObject("thresholds") }
                }.getOrNull()
                fun pick(key: String): Double? {
                    if (useGlobal) return null
                    val overrideValue = config.optDouble(key)
                    if (overrideValue > 0) return overrideValue
                    val manifestValue = manifestThresholds?.optDouble(key) ?: 0.0
                    return manifestValue.takeIf { it > 0 }
                }
                ModuleThresholdInput(
                    moduleId = entry.moduleId,
                    kind = entry.kind.name,
                    useGlobal = useGlobal,
                    maxRamMb = pick("max_ram_mb") ?: pick("maxRamMb"),
                    maxTempC = pick("max_temp_c") ?: pick("maxTempC"),
                    maxPowerRatio = pick("max_power_ratio") ?: pick("maxPowerRatio"),
                )
            }
    }

    private fun currentWorkerPid(): Int? {
        return try {
            synchronized(workerLock) { worker }?.processPid
        } catch (e: RemoteException) {
            null
        }
    }

    private fun hasActiveModules(): Boolean {
        return processTable.list().any {
            it.kind == ProcessKind.APP || it.state == ProcessState.RUNNING
        } || synchronized(pendingLock) { pendingScripts.isNotEmpty() }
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
        val restartable = mutableListOf<Pair<String, String>>()
        for (entry in crashed) {
            CoreEventCenter.emitState(entry.pid, entry.moduleId, "CRASHED", reason)
            publishScriptState(entry.pid, "CRASHED", reason)
            processTable.unregister(entry.pid)
            // La muerte del worker cuenta como fallo: relanza según la política
            // (ARCHITECTURE §2 Nivel 3 y UI-SPEC §3.3 Config).
            val config = settings.getModuleConfig(entry.moduleId)
            val policy = config.optString("restartPolicy", "on-failure")
            if (!shuttingDown && policy != "no") {
                restartable.add(entry.moduleId to policy)
            }
        }
        val shouldRebind = synchronized(workerLock) {
            val hadWorker = worker != null || workerBound
            worker = null
            workerBinder = null
            workerBound = false
            hadWorker && !shuttingDown && (hasActiveScriptsOrQueue() || restartable.isNotEmpty())
        }
        if (!shouldRebind) return
        try {
            unbindService(workerConnection)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "La conexión del worker ya estaba liberada", e)
        }
        bindWorker()
        for ((moduleId, policy) in restartable) {
            val maxRetries = settings.getModuleConfig(moduleId).optInt("maxRetries", 3)
            scheduleRestart(moduleId, policy, maxRetries)
        }
    }


    private fun hasActiveScriptsOrQueue(): Boolean {
        val running = processTable.list().any {
            it.kind == ProcessKind.SCRIPT && it.state == ProcessState.RUNNING
        }
        val pending = synchronized(pendingLock) { pendingScripts.isNotEmpty() }
        return running || pending
    }

    private fun startInForeground() {
        val notification = buildNotification(currentReasons().describe())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundActive = true
    }

    private fun updateForegroundNotification(reasonText: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(reasonText))
    }

    private fun buildNotification(reasonText: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val shutdownIntent = PendingIntent.getService(
            this,
            REQUEST_SHUTDOWN_HUB,
            Intent(this, HubCoreService::class.java).setAction(ACTION_SHUTDOWN_HUB),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openAppIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_APP,
            packageManager.getLaunchIntentForPackage(packageName)
                ?: Intent(this, HubCoreService::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Modular Hub activo")
            .setContentText(reasonText)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(
                Notification.Action.Builder(null, "Apagar Hub", shutdownIntent).build(),
            )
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
        val configJson: String,
    )

    companion object {
        private const val TAG = "HubCoreService"
        private const val CHANNEL_ID = "hub_core"
        private const val NOTIFICATION_ID = 1001
        private const val INTERRUPT_AFTER_MS = 3_000L
        private const val PREFS_CORE_STATE = "hub_core_state"
        private const val KEY_PREINSTALLS_DONE = "preinstalls_first_boot_done"
        private const val IDLE_GRACE_MS = 30_000L
        private const val RESTART_DELAY_MS = 2_000L
        private const val WAKELOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L
        private const val REQUEST_SHUTDOWN_HUB = 4201
        private const val REQUEST_OPEN_APP = 4202
        const val ACTION_SHUTDOWN_HUB = "com.modularhub.app.action.SHUTDOWN_HUB"
    }
}
