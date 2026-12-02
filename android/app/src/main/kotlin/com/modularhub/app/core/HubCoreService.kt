package com.modularhub.app.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.util.Log
import com.modularhub.app.R
import com.modularhub.app.ipc.ICoreCallback
import com.modularhub.app.ipc.IPythonWorker
import com.modularhub.app.worker.PythonWorkerService
import org.json.JSONObject

class HubCoreService : Service() {
    private val workerLock = Any()
    private var worker: IPythonWorker? = null
    private var workerBinder: IBinder? = null
    private var workerBound = false
    private var shuttingDown = false

    private val coreCallback = object : ICoreCallback.Stub() {
        override fun onLog(pid: Int, level: String?, tsMillis: Long, msg: String?) {
            Log.d(TAG, "pid=$pid $level $msg")
        }

        override fun onState(pid: Int, state: String?, detail: String?) {
            Log.i(TAG, "pid=$pid state=$state detail=$detail")
        }

        override fun syscall(pid: Int, requestJson: String?): String {
            return unsupportedSyscall(requestJson)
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
            synchronized(workerLock) {
                worker = remoteWorker
                workerBinder = binder
                workerBound = true
            }
            try {
                binder.linkToDeath(workerDeathRecipient, 0)
                remoteWorker.attach(coreCallback)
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
        bindWorker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        shuttingDown = true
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
        val shouldRebind = synchronized(workerLock) {
            val hadWorker = worker != null || workerBound
            worker = null
            workerBinder = null
            workerBound = false
            hadWorker && !shuttingDown
        }
        if (!shouldRebind) return
        try {
            unbindService(workerConnection)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "La conexión del worker ya estaba liberada", e)
        }
        bindWorker()
    }

    private fun unsupportedSyscall(requestJson: String?): String {
        val id = try {
            requestJson?.let { JSONObject(it).opt("id") } ?: JSONObject.NULL
        } catch (e: Exception) {
            JSONObject.NULL
        }
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put(
                "error",
                JSONObject()
                    .put("code", -32601)
                    .put("message", "method not implemented"),
            )
            .toString()
    }

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Modular Hub activo")
            .setContentText("Ejecutando módulos locales")
            .setOngoing(true)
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

    companion object {
        private const val TAG = "HubCoreService"
        private const val CHANNEL_ID = "hub_core"
        private const val NOTIFICATION_ID = 1001
    }
}
