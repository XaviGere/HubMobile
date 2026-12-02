package com.modularhub.app.core

import org.json.JSONException
import org.json.JSONObject

class SyscallDispatcher(
    private val processTable: ProcessTable,
    private val bus: InMemoryBus,
    private val telemetryProvider: TelemetryProvider,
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
        if (method !in implementedMethods) {
            return error(id, CODE_METHOD_NOT_FOUND, "method not implemented")
        }

        return when (method) {
            "sys.telemetry" -> result(id, telemetryResult())
            "bus.publish" -> dispatchBusPublish(pid, params, id)
            "bus.subscribe" -> dispatchBusSubscribe(pid, params, id)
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
        return result(id, JSONObject().put("subscribed", true))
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

        private val methodPermissions = mapOf(
            "kv.get" to "kv_storage",
            "kv.set" to "kv_storage",
            "kv.delete" to "kv_storage",
            "mqtt.publish" to "mqtt",
            "mqtt.subscribe" to "mqtt",
            "worker.runScript" to "invoke_scripts",
            "sys.location" to "gps",
            "sys.notify" to "notifications",
        )
        private val permissionlessMethods = setOf("sys.telemetry", "bus.publish", "bus.subscribe")
        private val implementedMethods = setOf("sys.telemetry", "bus.publish", "bus.subscribe")
        private val allMethods = methodPermissions.keys + permissionlessMethods
    }
}
