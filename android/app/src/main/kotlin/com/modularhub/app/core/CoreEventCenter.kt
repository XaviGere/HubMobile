package com.modularhub.app.core

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.EventChannel

object CoreEventCenter {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var sink: EventChannel.EventSink? = null

    @Volatile
    private var lastCatalogEvent: Map<String, Any>? = null

    fun setSink(events: EventChannel.EventSink?) {
        sink = events
        val catalogEvent = if (events != null) lastCatalogEvent else null
        if (catalogEvent != null) {
            mainHandler.post { events?.success(catalogEvent) }
        }
    }

    fun emitLog(pid: Int, moduleId: String, level: String, tsMillis: Long, msg: String) {
        emit(
            mapOf(
                "type" to "log",
                "pid" to pid,
                "moduleId" to moduleId,
                "level" to level,
                "ts" to tsMillis,
                "msg" to msg,
            ),
        )
    }

    fun emitState(pid: Int, moduleId: String, state: String, detail: String) {
        emit(
            mapOf(
                "type" to "state",
                "pid" to pid,
                "moduleId" to moduleId,
                "state" to state,
                "detail" to detail,
                "ts" to System.currentTimeMillis(),
            ),
        )
    }

    fun emitCatalogChanged(moduleId: String, action: String) {
        val event = mapOf(
            "type" to "catalog",
            "pid" to 0,
            "moduleId" to moduleId,
            "state" to action,
            "ts" to System.currentTimeMillis(),
        )
        lastCatalogEvent = event
        emit(event)
    }

    fun emitUpdateProgress(downloadedBytes: Long, totalBytes: Long) {
        emit(
            mapOf(
                "type" to "hub_update",
                "pid" to 0,
                "moduleId" to "",
                "state" to "downloading",
                "downloadedBytes" to downloadedBytes,
                "totalBytes" to totalBytes,
                "ts" to System.currentTimeMillis(),
            ),
        )
    }

    fun emitUpdateState(state: String, detail: String) {
        emit(
            mapOf(
                "type" to "hub_update",
                "pid" to 0,
                "moduleId" to "",
                "state" to state,
                "detail" to detail,
                "ts" to System.currentTimeMillis(),
            ),
        )
    }

    fun emitTelemetry(event: Map<String, Any>) {
        emit(event)
    }

    private fun emit(event: Map<String, Any>) {
        val current = sink ?: return
        mainHandler.post {
            current.success(event)
        }
    }
}
