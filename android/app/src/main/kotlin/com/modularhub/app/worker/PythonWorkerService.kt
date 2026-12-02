package com.modularhub.app.worker

import android.app.Service
import android.content.Intent
import android.os.IBinder

class PythonWorkerService : Service() {
    private lateinit var bridge: WorkerBridge

    override fun onCreate() {
        super.onCreate()
        bridge = WorkerBridge(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder = bridge

    override fun onDestroy() {
        bridge.close()
        super.onDestroy()
    }
}
