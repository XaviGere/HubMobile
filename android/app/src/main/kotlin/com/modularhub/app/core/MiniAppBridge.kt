package com.modularhub.app.core

import org.json.JSONObject

class MiniAppBridge(
    private val pid: Int,
    private val requestHandler: (Int, String) -> String,
) {
    fun handleMessage(message: String): String {
        val request = try {
            JSONObject(message)
        } catch (e: Exception) {
            return requestHandler(pid, message)
        }
        val id = if (request.has("id")) request.get("id") else JSONObject.NULL
        if (request.has("pid") || request.has("module_id")) {
            return error(id, "pid and module_id are selected by the native bridge").toString()
        }
        return try {
            requestHandler(pid, message)
        } catch (e: Exception) {
            error(id, e.message ?: "internal bridge error", SyscallDispatcher.CODE_INTERNAL_ERROR).toString()
        }
    }

    private fun error(
        id: Any,
        message: String,
        code: Int = SyscallDispatcher.CODE_INVALID_PARAMS,
    ): JSONObject {
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
    }
}
