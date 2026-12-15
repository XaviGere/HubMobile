package com.modularhub.app.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Ajustes persistentes del Hub en el proceso principal (SharedPreferences).
 * Los lee el Watchdog, el ciclo de vida del servicio y la UI vía MethodChannel.
 */
class HubSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var keepAliveEnabled: Boolean
        get() = prefs.getBoolean(KEY_KEEP_ALIVE, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_ALIVE, value).apply()

    // ---- Umbrales globales del Watchdog (Perfil) ----
    var globalRamLimitMb: Int
        get() = prefs.getInt(KEY_RAM_LIMIT_MB, 400)
        set(value) = prefs.edit().putInt(KEY_RAM_LIMIT_MB, value).apply()

    var globalMaxTempC: Float
        get() = prefs.getFloat(KEY_MAX_TEMP_C, 42f)
        set(value) = prefs.edit().putFloat(KEY_MAX_TEMP_C, value).apply()

    var globalPowerRatio: Float
        get() = prefs.getFloat(KEY_POWER_RATIO, 2.5f)
        set(value) = prefs.edit().putFloat(KEY_POWER_RATIO, value).apply()

    var gracePeriodSec: Int
        get() = prefs.getInt(KEY_GRACE_SEC, 60)
        set(value) = prefs.edit().putInt(KEY_GRACE_SEC, value).apply()

    /** Acción automática: warn | throttle | stop */
    var thresholdAction: String
        get() = prefs.getString(KEY_ACTION, "warn") ?: "warn"
        set(value) = prefs.edit().putString(KEY_ACTION, value).apply()

    // ---- Línea base de consumo ----
    var baselineMa: Float
        get() = prefs.getFloat(KEY_BASELINE_MA, 0f)
        set(value) = prefs.edit().putFloat(KEY_BASELINE_MA, value).apply()

    var baselineCalibratedAt: Long
        get() = prefs.getLong(KEY_BASELINE_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_BASELINE_AT, value).apply()

    // ---- Configuración de ejecución por módulo (script o mini-app) ----
    fun getModuleConfig(moduleId: String): JSONObject {
        val raw = prefs.getString(KEY_MODULE_CONFIG_PREFIX + moduleId, null)
        return try {
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        } catch (e: Exception) {
            JSONObject()
        }
    }

    fun setModuleConfig(moduleId: String, config: JSONObject) {
        prefs.edit()
            .putString(KEY_MODULE_CONFIG_PREFIX + moduleId, config.toString())
            .apply()
    }

    fun deleteModuleConfig(moduleId: String) {
        prefs.edit().remove(KEY_MODULE_CONFIG_PREFIX + moduleId).apply()
    }

    fun exportGlobalSettings(): Map<String, Any?> {
        return mapOf(
            "keepAliveEnabled" to keepAliveEnabled,
            "ramLimitMb" to globalRamLimitMb,
            "maxTempC" to globalMaxTempC.toDouble(),
            "powerRatio" to globalPowerRatio.toDouble(),
            "gracePeriodSec" to gracePeriodSec,
            "thresholdAction" to thresholdAction,
            "baselineMa" to baselineMa.toDouble(),
            "baselineCalibratedAt" to baselineCalibratedAt,
        )
    }

    fun applyGlobalSettings(args: Map<String, Any?>) {
        val editor = prefs.edit()
        (args["keepAliveEnabled"] as? Boolean)?.let { editor.putBoolean(KEY_KEEP_ALIVE, it) }
        (args["ramLimitMb"] as? Number)?.let { editor.putInt(KEY_RAM_LIMIT_MB, it.toInt()) }
        (args["maxTempC"] as? Number)?.let { editor.putFloat(KEY_MAX_TEMP_C, it.toFloat()) }
        (args["powerRatio"] as? Number)?.let { editor.putFloat(KEY_POWER_RATIO, it.toFloat()) }
        (args["gracePeriodSec"] as? Number)?.let { editor.putInt(KEY_GRACE_SEC, it.toInt()) }
        (args["thresholdAction"] as? String)?.let { editor.putString(KEY_ACTION, it) }
        editor.apply()
    }

    companion object {
        private const val PREFS_NAME = "hub_settings"
        private const val KEY_KEEP_ALIVE = "keep_alive_enabled"
        private const val KEY_RAM_LIMIT_MB = "global_ram_limit_mb"
        private const val KEY_MAX_TEMP_C = "global_max_temp_c"
        private const val KEY_POWER_RATIO = "global_power_ratio"
        private const val KEY_GRACE_SEC = "global_grace_sec"
        private const val KEY_ACTION = "global_threshold_action"
        private const val KEY_BASELINE_MA = "baseline_ma"
        private const val KEY_BASELINE_AT = "baseline_calibrated_at"
        private const val KEY_MODULE_CONFIG_PREFIX = "module_config_"
    }
}
