package com.modularhub.app.core

import kotlin.math.abs

/**
 * Lógica pura del Watchdog (ARCHITECTURE §2 y §3): sin dependencias de Android
 * para poder testearla con fuentes de datos falsas inyectadas.
 */

/**
 * Normalización de `BatteryManager.BATTERY_PROPERTY_CURRENT_NOW`.
 * La mayoría de los equipos reporta microamperios (µA) con signo negativo al
 * descargar; otros reportan miliamperios (mA) o con signo positivo al descargar.
 * Heurística documentada: valores con magnitud >= 10000 se interpretan como µA
 * (una descarga de 10 mA o menos en µA es indistinguible de mA, pero es un rango
 * despreciable para el ratio de consumo); magnitudes menores se asumen ya en mA.
 * El resultado es siempre la corriente de descarga en mA en valor absoluto.
 */
object CurrentNormalizer {
    fun normalizeDischargeMa(raw: Long?): Double? {
        if (raw == null || raw == 0L || raw == Long.MIN_VALUE) return null
        val magnitude = abs(raw)
        return if (magnitude >= 10_000L) magnitude / 1000.0 else magnitude.toDouble()
    }
}

data class GlobalThresholds(
    val ramLimitMb: Double,
    val maxTempC: Double,
    val maxPowerRatio: Double,
    val gracePeriodSec: Long,
    val action: String, // "warn" | "throttle" | "stop"
)

/** Umbrales individuales de un módulo; null o useGlobal = heredar el global. */
data class ModuleThresholdInput(
    val moduleId: String,
    val kind: String, // "SCRIPT" | "APP"
    val useGlobal: Boolean = true,
    val maxRamMb: Double? = null,
    val maxTempC: Double? = null,
    val maxPowerRatio: Double? = null,
)

data class EffectiveThresholds(
    val maxRamMb: Double,
    val maxTempC: Double,
    val maxPowerRatio: Double,
)

fun resolveThresholds(
    global: GlobalThresholds,
    module: ModuleThresholdInput,
): EffectiveThresholds {
    if (module.useGlobal) {
        return EffectiveThresholds(global.ramLimitMb, global.maxTempC, global.maxPowerRatio)
    }
    return EffectiveThresholds(
        maxRamMb = module.maxRamMb ?: global.ramLimitMb,
        maxTempC = module.maxTempC ?: global.maxTempC,
        maxPowerRatio = module.maxPowerRatio ?: global.maxPowerRatio,
    )
}

data class WatchdogSample(
    val workerPssMb: Double?,
    val tempC: Double?,
    val currentMa: Double?,
    val baselineMa: Double,
) {
    /** Ratio de consumo actual sobre la línea base; null si no se puede calcular. */
    val powerRatio: Double?
        get() {
            val current = currentMa ?: return null
            if (baselineMa <= 0.0) return null
            return current / baselineMa
        }
}

data class WatchdogViolation(
    val moduleId: String,
    val metric: String, // "ram" | "temp" | "power"
    val value: Double,
    val limit: Double,
    val action: String,
)

data class WatchdogDecision(
    val workerHardKill: Boolean,
    val violations: List<WatchdogViolation>,
)

/**
 * Decide acciones ante una muestra. Mantiene internamente desde cuándo cada
 * combinación módulo+métrica supera su umbral para aplicar el grace period.
 * La RAM del worker usa el hard limit global y mata el proceso sin gracia.
 * Las métricas térmica y de consumo no son atribuibles por proceso en v1
 * (todos los scripts comparten `:python_worker`), así que se evalúa el umbral
 * efectivo de cada módulo activo contra la misma muestra global.
 */
class WatchdogDecider(
    private val globalProvider: () -> GlobalThresholds,
) {
    private val exceededSince = mutableMapOf<String, Long>()

    fun evaluate(
        sample: WatchdogSample,
        activeModules: List<ModuleThresholdInput>,
        nowMs: Long,
    ): WatchdogDecision {
        val global = globalProvider()
        val workerHardKill = sample.workerPssMb != null && sample.workerPssMb > global.ramLimitMb
        val violations = mutableListOf<WatchdogViolation>()
        val seenKeys = mutableSetOf<String>()

        for (module in activeModules) {
            val effective = resolveThresholds(global, module)
            checkMetric(
                violations, seenKeys, module, "ram",
                sample.workerPssMb, effective.maxRamMb, global, nowMs,
            )
            checkMetric(
                violations, seenKeys, module, "temp",
                sample.tempC, effective.maxTempC, global, nowMs,
            )
            checkMetric(
                violations, seenKeys, module, "power",
                sample.powerRatio, effective.maxPowerRatio, global, nowMs,
            )
        }
        // Limpiar ventanas de módulos/métricas que ya no aplican.
        val iterator = exceededSince.keys.iterator()
        while (iterator.hasNext()) {
            if (iterator.next() !in seenKeys) {
                iterator.remove()
            }
        }
        return WatchdogDecision(workerHardKill, violations)
    }

    private fun checkMetric(
        violations: MutableList<WatchdogViolation>,
        seenKeys: MutableSet<String>,
        module: ModuleThresholdInput,
        metric: String,
        value: Double?,
        limit: Double,
        global: GlobalThresholds,
        nowMs: Long,
    ) {
        if (value == null) return
        val key = "${module.moduleId}|$metric"
        if (value <= limit) {
            exceededSince.remove(key)
            return
        }
        seenKeys.add(key)
        val since = exceededSince.getOrPut(key) { nowMs }
        val exceededMs = nowMs - since
        if (exceededMs >= global.gracePeriodSec * 1000L) {
            violations.add(
                WatchdogViolation(
                    moduleId = module.moduleId,
                    metric = metric,
                    value = value,
                    limit = limit,
                    action = global.action,
                ),
            )
        }
    }

    fun reset() {
        exceededSince.clear()
    }
}

/** Promedio móvil exponencial para la línea base de consumo en reposo. */
class BaselineTracker(
    initialMa: Double = 0.0,
    private val alpha: Double = 0.2,
) {
    var valueMa: Double = initialMa
        private set

    fun update(sampleMa: Double): Double {
        valueMa = if (valueMa <= 0.0) {
            sampleMa
        } else {
            valueMa + alpha * (sampleMa - valueMa)
        }
        return valueMa
    }
}
