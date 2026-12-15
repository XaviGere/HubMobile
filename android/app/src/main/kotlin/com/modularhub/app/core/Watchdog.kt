package com.modularhub.app.core

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import com.modularhub.app.R
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Watchdog nativo de RAM, temperatura y consumo (ARCHITECTURE §2 y §3).
 * Vive en el proceso principal; toda la E/S y el muestreo corren en su propio
 * hilo y el ciclo sólo está activo mientras haya módulos activos, el modo
 * siempre activo esté encendido o una calibración de línea base en curso.
 */
class Watchdog(
    private val context: Context,
    private val settings: HubSettings,
    private val activeModulesProvider: () -> List<ModuleThresholdInput>,
    private val workerPidProvider: () -> Int?,
    private val stopModuleScripts: (moduleId: String) -> Unit,
    private val closeMiniApp: (moduleId: String) -> Unit,
    private val hardKillWorker: () -> Unit,
    private val isForegroundAlive: () -> Boolean,
) {
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "hub-watchdog").apply { isDaemon = true }
    }
    private var tickTask: ScheduledFuture<*>? = null
    private val decider = WatchdogDecider { globalThresholds() }
    private val baselineTracker = BaselineTracker(settings.baselineMa.toDouble())

    private val calibrationLock = Any()
    private var calibrationStartedAt = 0L
    private val calibrationSamples = mutableListOf<Double>()

    @Volatile
    private var lastSample: WatchdogSample? = null

    // ---- Control del ciclo ----

    @Synchronized
    fun ensureRunning() {
        if (tickTask != null) return
        tickTask = executor.scheduleWithFixedDelay(
            { runCatching { tick() }.onFailure { Log.w(TAG, "Error en tick del watchdog", it) } },
            0,
            SAMPLE_PERIOD_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    @Synchronized
    fun ensureStopped() {
        if (isCalibrating()) return
        tickTask?.cancel(false)
        tickTask = null
        decider.reset()
    }

    fun close() {
        tickTask?.cancel(false)
        executor.shutdownNow()
    }

    /**
     * Decide si el muestreo debe estar activo: corre con módulos activos, con
     * el modo siempre activo (servicio vivo en reposo, alimenta la línea base)
     * o durante una calibración.
     */
    fun reevaluate(modulesActive: Boolean) {
        if (modulesActive || settings.keepAliveEnabled || isCalibrating()) {
            ensureRunning()
        } else {
            ensureStopped()
        }
    }

    // ---- Calibración de línea base ----

    /** Inicia la medición en reposo (~30 s). Devuelve "started" o "modules_active". */
    fun calibrateBaseline(): String {
        synchronized(calibrationLock) {
            if (activeModulesProvider().isNotEmpty()) {
                return "modules_active"
            }
            calibrationStartedAt = System.currentTimeMillis()
            calibrationSamples.clear()
        }
        ensureRunning()
        return "started"
    }

    fun isCalibrating(): Boolean = synchronized(calibrationLock) { calibrationStartedAt > 0L }

    fun calibrationState(): Map<String, Any?> {
        synchronized(calibrationLock) {
            return mapOf(
                "calibrating" to (calibrationStartedAt > 0L),
                "samples" to calibrationSamples.size,
                "baselineMa" to settings.baselineMa.toDouble(),
                "baselineCalibratedAt" to settings.baselineCalibratedAt,
            )
        }
    }

    /** Última muestra recolectada, para la UI de telemetría. */
    fun snapshot(): Map<String, Any?> {
        val sample = lastSample
        return mapOf(
            "serviceActive" to isForegroundAlive(),
            "workerRamMb" to (sample?.workerPssMb ?: 0.0),
            "ramLimitMb" to settings.globalRamLimitMb.toDouble(),
            "tempC" to (sample?.tempC ?: 0.0),
            "currentMa" to (sample?.currentMa ?: 0.0),
            "baselineMa" to settings.baselineMa.toDouble(),
            "powerRatio" to (sample?.powerRatio ?: 0.0),
            "calibrating" to isCalibrating(),
            "baselineCalibratedAt" to settings.baselineCalibratedAt,
        )
    }

    // ---- Muestreo ----

    private fun tick() {
        val now = System.currentTimeMillis()
        val sample = collectSample()
        lastSample = sample
        val modules = activeModulesProvider()

        if (modules.isEmpty()) {
            // Reposo: alimenta la línea base (EMA) y la calibración manual.
            sample.currentMa?.let { current ->
                baselineTracker.update(current)
                settings.baselineMa = baselineTracker.valueMa.toFloat()
            }
            updateCalibration(now, sample)
        } else {
            enforce(sample, modules, now)
        }
        emitTelemetry(sample, modules.size)
    }

    private fun updateCalibration(now: Long, sample: WatchdogSample) {
        val finish: Boolean
        val average: Double
        synchronized(calibrationLock) {
            if (calibrationStartedAt <= 0L) return
            sample.currentMa?.let { calibrationSamples.add(it) }
            finish = now - calibrationStartedAt >= CALIBRATION_MS
            average = if (calibrationSamples.isEmpty()) 0.0 else calibrationSamples.average()
            if (finish) {
                calibrationStartedAt = 0L
                calibrationSamples.clear()
            }
        }
        if (finish && average > 0.0) {
            baselineTracker.update(average)
            settings.baselineMa = average.toFloat()
            settings.baselineCalibratedAt = now
            Log.i(TAG, "Línea base calibrada: ${average} mA")
        }
    }

    private fun enforce(sample: WatchdogSample, modules: List<ModuleThresholdInput>, now: Long) {
        val decision = decider.evaluate(sample, modules, now)
        if (decision.workerHardKill) {
            // Nivel 3 (ARCHITECTURE §2): la RAM del worker superó el hard limit.
            Log.w(TAG, "RAM de :python_worker sobre el hard limit: matando proceso")
            notifyWarn(
                "RAM del worker sobre el límite",
                "Se reinició :python_worker (${sample.workerPssMb?.toInt()} MB usados).",
            )
            hardKillWorker()
            return
        }
        for (violation in decision.violations) {
            Log.w(
                TAG,
                "Umbral ${violation.metric} superado en ${violation.moduleId}: " +
                    "${violation.value} > ${violation.limit} → ${violation.action}",
            )
            when (violation.action) {
                "warn" -> notifyWarn(
                    "Consumo anormal en ${violation.moduleId}",
                    describeViolation(violation),
                )
                // "throttle": sin mecanismo de CPU por hilo en v1, se implementa
                // como stop de scripts no críticos (documentado en ARCHITECTURE §3).
                "throttle", "stop" -> stopModule(violation)
            }
        }
    }

    private fun stopModule(violation: WatchdogViolation) {
        notifyWarn(
            "Módulo detenido por el Watchdog",
            "${violation.moduleId}: ${describeViolation(violation)}",
        )
        stopModuleScripts(violation.moduleId)
        closeMiniApp(violation.moduleId)
    }

    private fun describeViolation(violation: WatchdogViolation): String {
        return when (violation.metric) {
            "ram" -> "RAM ${violation.value.toInt()} MB sobre ${violation.limit.toInt()} MB"
            "temp" -> "Batería a ${"%.1f".format(violation.value)} °C (máx ${violation.limit.toInt()} °C)"
            else -> "Consumo ${"%.1f".format(violation.value)}x sobre la base (máx ${"%.1f".format(violation.limit)}x)"
        }
    }

    // ---- Fuentes de datos reales ----

    private fun collectSample(): WatchdogSample {
        return WatchdogSample(
            workerPssMb = readWorkerPssMb(),
            tempC = readBatteryTempC(),
            currentMa = readCurrentMa(),
            baselineMa = settings.baselineMa.toDouble(),
        )
    }

    private fun readWorkerPssMb(): Double? {
        val pid = workerPidProvider() ?: return null
        if (pid <= 0) return null
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return null
        return try {
            val infos = manager.getProcessMemoryInfo(intArrayOf(pid))
            val pssKb = infos.firstOrNull()?.totalPss ?: return null
            pssKb / 1024.0
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer PSS del worker", e)
            null
        }
    }

    private fun readBatteryTempC(): Double? {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val tenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (tenths == Int.MIN_VALUE) return null
        return tenths / 10.0
    }

    private fun readCurrentMa(): Double? {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            ?: return null
        val raw = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        return CurrentNormalizer.normalizeDischargeMa(raw)
    }

    // ---- Salidas ----

    private fun emitTelemetry(sample: WatchdogSample, activeModuleCount: Int) {
        val ratio = sample.powerRatio
        CoreEventCenter.emitTelemetry(
            mapOf(
                "type" to "telemetry",
                "pid" to 0,
                "moduleId" to "",
                "ts" to System.currentTimeMillis(),
                "serviceActive" to isForegroundAlive(),
                "activeModules" to activeModuleCount,
                "workerRamMb" to (sample.workerPssMb ?: 0.0),
                "ramLimitMb" to settings.globalRamLimitMb.toDouble(),
                "tempC" to (sample.tempC ?: 0.0),
                "currentMa" to (sample.currentMa ?: 0.0),
                "baselineMa" to settings.baselineMa.toDouble(),
                "powerRatio" to (ratio ?: 0.0),
                "calibrating" to isCalibrating(),
            ),
        )
    }

    private fun globalThresholds(): GlobalThresholds {
        return GlobalThresholds(
            ramLimitMb = settings.globalRamLimitMb.toDouble(),
            maxTempC = settings.globalMaxTempC.toDouble(),
            maxPowerRatio = settings.globalPowerRatio.toDouble(),
            gracePeriodSec = settings.gracePeriodSec.toLong(),
            action = settings.thresholdAction,
        )
    }

    private fun notifyWarn(title: String, body: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(WARN_CHANNEL_ID, "Alertas del Hub", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, WARN_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        manager.notify(
            WARN_NOTIFICATION_ID,
            builder
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .build(),
        )
    }

    companion object {
        private const val TAG = "HubWatchdog"
        private const val SAMPLE_PERIOD_MS = 5_000L
        private const val CALIBRATION_MS = 30_000L
        private const val WARN_CHANNEL_ID = "hub_watchdog"
        private const val WARN_NOTIFICATION_ID = 1002
    }
}
