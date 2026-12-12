package com.modularhub.app.core

import com.modularhub.app.modules.KeyValueCodec
import com.modularhub.app.modules.KeyValueStore
import com.modularhub.app.modules.KeyValueValidationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

interface NotificationGateway {
    fun postNotification(title: String, body: String): String?
}

interface ScriptRunner {
    fun runScript(scriptId: String, argsJson: String): Int
}

class SyscallDispatcher(
    private val processTable: ProcessTable,
    private val bus: InMemoryBus,
    private val telemetryProvider: TelemetryProvider,
    private val keyValueStore: KeyValueStore,
    private val notificationGateway: NotificationGateway? = null,
    private val scriptRunner: ScriptRunner? = null,
    private val locationProvider: LocationProvider? = null,
    private val locationPermissionGatewayForPid: (Int) -> LocationPermissionGateway? = { null },
) {
    fun dispatch(
        pid: Int,
        method: String,
        params: JSONObject?,
        id: Any = JSONObject.NULL,
    ): JSONObject {
        val process = processTable.get(pid)
            ?: return error(id, CODE_PERMISSION_DENIED, "permission denied")
        if (method !in allMethods) {
            return error(id, CODE_METHOD_NOT_FOUND, "method not found")
        }

        val requiredPermission = methodPermissions[method]
        if (requiredPermission != null && requiredPermission !in process.permissions) {
            return error(id, CODE_PERMISSION_DENIED, "permission denied")
        }
        if (hasModuleIdParam(params)) {
            return error(id, CODE_INVALID_PARAMS, "module_id cannot be selected by params")
        }
        if (method !in implementedMethods) {
            return error(id, CODE_METHOD_NOT_FOUND, "method not implemented")
        }

        return when (method) {
            "sys.telemetry" -> result(id, telemetryResult())
            "sys.notify" -> dispatchSysNotify(params, id)
            "bus.publish" -> dispatchBusPublish(pid, params, id)
            "bus.subscribe" -> dispatchBusSubscribe(pid, params, id)
            "kv.get" -> dispatchKvGet(process.moduleId, params, id)
            "kv.set" -> dispatchKvSet(process.moduleId, params, id)
            "kv.delete" -> dispatchKvDelete(process.moduleId, params, id)
            "kv.list" -> dispatchKvList(process.moduleId, params, id)
            "sys.location" -> dispatchSysLocation(process, id)
            "worker.runScript" -> dispatchWorkerRunScript(params, id)
            else -> error(id, CODE_METHOD_NOT_FOUND, "method not implemented")
        }
    }

    fun handleRequest(pid: Int, requestJson: String): String {
        val request = try {
            JSONObject(requestJson)
        } catch (e: JSONException) {
            return error(JSONObject.NULL, CODE_PARSE_ERROR, "parse error").toString()
        }

        val id = if (request.has("id")) request.get("id") else JSONObject.NULL
        if (request.optString("jsonrpc") != "2.0") {
            return error(id, CODE_INVALID_PARAMS, "invalid JSON-RPC version").toString()
        }
        val method = request.opt("method") as? String
            ?: return error(id, CODE_INVALID_PARAMS, "method must be a string").toString()
        val rawParams = if (request.has("params") && !request.isNull("params")) {
            request.get("params")
        } else {
            null
        }
        if (rawParams != null && rawParams !is JSONObject) {
            return error(id, CODE_INVALID_PARAMS, "params must be an object").toString()
        }
        return dispatch(pid, method, rawParams, id).toString()
    }

    private fun dispatchBusPublish(pid: Int, params: JSONObject?, id: Any): JSONObject {
        val topic = validTopic(params) ?: return invalidParams(id, "topic must be a non-empty string")
        if (params?.has("payload") != true) {
            return invalidParams(id, "payload is required")
        }
        val published = bus.publish(pid, topic, jsonValue(params, "payload"))
        return result(id, JSONObject().put("published", published))
    }

    private fun dispatchBusSubscribe(pid: Int, params: JSONObject?, id: Any): JSONObject {
        val topic = validTopic(params) ?: return invalidParams(id, "topic must be a non-empty string")
        bus.subscribe(pid, topic)
        publishCurrentScriptStateIfNeeded(topic)
        return result(id, JSONObject().put("subscribed", true))
    }

    private fun publishCurrentScriptStateIfNeeded(topic: String) {
        val match = SCRIPT_STATE_TOPIC_REGEX.matchEntire(topic) ?: return
        val targetPid = match.groupValues[1].toIntOrNull() ?: return
        val process = processTable.get(targetPid) ?: return
        if (process.kind != ProcessKind.SCRIPT) return
        val payload = JSONObject()
            .put("pid", targetPid)
            .put("state", process.state.name)
            .put("detail", "")
        bus.publish(targetPid, topic, payload)
    }

    private fun dispatchSysNotify(params: JSONObject?, id: Any): JSONObject {
        val title = params?.opt("title") as? String
        if (title.isNullOrBlank()) return invalidParams(id, "title must be a non-empty string")
        val rawBody = params.opt("body")
        if (rawBody != null && rawBody !is String) return invalidParams(id, "body must be a string")
        val gateway = notificationGateway
            ?: return error(id, CODE_METHOD_NOT_FOUND, "method not implemented")
        val failure = try {
            gateway.postNotification(title, rawBody as? String ?: "")
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
        return if (failure == null) {
            result(id, true)
        } else {
            error(id, CODE_INTERNAL_ERROR, failure)
        }
    }

    private fun dispatchSysLocation(process: ProcessEntry, id: Any): JSONObject {
        val provider = locationProvider
            ?: return error(id, CODE_METHOD_NOT_FOUND, "method not implemented")
        var granted = provider.hasLocationPermission()
        if (!granted && process.kind == ProcessKind.APP) {
            val grantedByGateway = try {
                locationPermissionGatewayForPid(process.pid)?.requestLocationPermission() == true
            } catch (_: Exception) {
                false
            }
            granted = grantedByGateway && provider.hasLocationPermission()
        }
        if (!granted) {
            return error(id, CODE_PERMISSION_DENIED, LOCATION_PERMISSION_DENIED_MESSAGE)
        }
        val fix = try {
            provider.getLocation(LOCATION_TIMEOUT_MS)
        } catch (e: Exception) {
            return error(id, CODE_INTERNAL_ERROR, e.message ?: e.javaClass.simpleName)
        }
        if (fix == null) {
            return error(id, CODE_INTERNAL_ERROR, "location unavailable")
        }
        return result(
            id,
            JSONObject()
                .put("lat", fix.latitude)
                .put("lng", fix.longitude)
                .put("accuracy", fix.accuracyMeters ?: JSONObject.NULL),
        )
    }

    private fun dispatchWorkerRunScript(params: JSONObject?, id: Any): JSONObject {
        val scriptId = params?.opt("script_id") as? String
        if (scriptId.isNullOrBlank()) return invalidParams(id, "script_id must be a non-empty string")
        val rawArgs = params.opt("args")
        if (rawArgs != null && rawArgs !is JSONObject) return invalidParams(id, "args must be an object")
        val runner = scriptRunner
            ?: return error(id, CODE_METHOD_NOT_FOUND, "method not implemented")
        return try {
            val scriptPid = runner.runScript(scriptId, (rawArgs as? JSONObject)?.toString() ?: "{}")
            result(id, JSONObject().put("pid", scriptPid))
        } catch (e: Exception) {
            error(id, CODE_INTERNAL_ERROR, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun dispatchKvGet(moduleId: String, params: JSONObject?, id: Any): JSONObject {
        val key = validKvKey(params) ?: return invalidParams(id, "key must be a string of 1..128 characters")
        return try {
            result(id, keyValueStore.get(moduleId, key) ?: JSONObject.NULL)
        } catch (e: KeyValueValidationException) {
            invalidParams(id, e.message ?: "invalid kv key")
        }
    }

    private fun dispatchKvSet(moduleId: String, params: JSONObject?, id: Any): JSONObject {
        val key = validKvKey(params) ?: return invalidParams(id, "key must be a string of 1..128 characters")
        if (params?.has("value") != true) {
            return invalidParams(id, "value is required")
        }
        return try {
            keyValueStore.set(moduleId, key, jsonValue(params, "value"))
            result(id, true)
        } catch (e: KeyValueValidationException) {
            invalidParams(id, e.message ?: "invalid kv value")
        }
    }

    private fun dispatchKvDelete(moduleId: String, params: JSONObject?, id: Any): JSONObject {
        val key = validKvKey(params) ?: return invalidParams(id, "key must be a string of 1..128 characters")
        return try {
            result(id, keyValueStore.delete(moduleId, key))
        } catch (e: KeyValueValidationException) {
            invalidParams(id, e.message ?: "invalid kv key")
        }
    }

    private fun dispatchKvList(moduleId: String, params: JSONObject?, id: Any): JSONObject {
        val keys = JSONArray()
        for (key in keyValueStore.listKeys(moduleId)) {
            keys.put(key)
        }
        return result(id, keys)
    }

    private fun hasModuleIdParam(params: JSONObject?): Boolean {
        return params?.has("module_id") == true
    }

    private fun validKvKey(params: JSONObject?): String? {
        val key = params?.opt("key") as? String ?: return null
        return key.takeIf { it.length in 1..KeyValueCodec.MAX_KEY_LENGTH }
    }

    private fun telemetryResult(): JSONObject {
        return JSONObject()
            .put("battery_percent", nullableValue(telemetryProvider.batteryPercent()))
            .put("temperature_c", nullableValue(telemetryProvider.temperatureC()))
            .put("power_ratio", nullableValue(telemetryProvider.powerRatio()))
    }

    private fun validTopic(params: JSONObject?): String? {
        val topic = params?.opt("topic") as? String ?: return null
        return topic.takeIf { it.isNotBlank() }
    }

    private fun jsonValue(params: JSONObject, key: String): Any? {
        val value = params.get(key)
        return if (value === JSONObject.NULL) null else value
    }

    private fun nullableValue(value: Any?): Any {
        return value ?: JSONObject.NULL
    }

    private fun invalidParams(id: Any, message: String): JSONObject {
        return error(id, CODE_INVALID_PARAMS, message)
    }

    private fun result(id: Any, value: Any): JSONObject {
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", value)
    }

    private fun error(id: Any, code: Int, message: String): JSONObject {
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put(
                "error",
                JSONObject()
                    .put("code", code)
                    .put("message", message),
            )
    }

    companion object {
        const val CODE_PERMISSION_DENIED = -32001
        const val CODE_METHOD_NOT_FOUND = -32601
        const val CODE_INVALID_PARAMS = -32602
        const val CODE_PARSE_ERROR = -32700
        const val CODE_INTERNAL_ERROR = -32603
        const val LOCATION_PERMISSION_DENIED_MESSAGE = "location permission denied by user"
        private const val LOCATION_TIMEOUT_MS = 15_000L
        private val SCRIPT_STATE_TOPIC_REGEX = Regex("^sys\\.script\\.(\\d+)\\.state$")

        private val methodPermissions = mapOf(
            "kv.get" to "kv_storage",
            "kv.set" to "kv_storage",
            "kv.delete" to "kv_storage",
            "kv.list" to "kv_storage",
            "mqtt.publish" to "mqtt",
            "mqtt.subscribe" to "mqtt",
            "worker.runScript" to "invoke_scripts",
            "sys.location" to "gps",
            "sys.notify" to "notifications",
        )
        private val permissionlessMethods = setOf("sys.telemetry", "bus.publish", "bus.subscribe")
        private val implementedMethods = setOf(
            "sys.telemetry",
            "sys.notify",
            "bus.publish",
            "bus.subscribe",
            "kv.get",
            "kv.set",
            "kv.delete",
            "kv.list",
            "sys.location",
            "worker.runScript",
        )
        private val allMethods = methodPermissions.keys + permissionlessMethods
    }
}
