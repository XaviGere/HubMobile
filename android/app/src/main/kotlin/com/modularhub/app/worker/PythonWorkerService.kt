package com.modularhub.app.worker

import android.app.Service
import android.content.Intent
import android.os.IBinder

class PythonWorkerService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
