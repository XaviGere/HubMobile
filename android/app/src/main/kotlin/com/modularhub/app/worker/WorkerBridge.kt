package com.modularhub.app.worker

import android.content.Context
import android.os.Process
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.PyObject
import com.chaquo.python.android.AndroidPlatform
import com.modularhub.app.ipc.ICoreCallback
import com.modularhub.app.ipc.IPythonWorker
import java.util.concurrent.Executors

class WorkerBridge(private val context: Context) : IPythonWorker.Stub() {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "python-worker-bridge")
    }

    @Volatile
    private var runtime: PyObject? = null

    @Volatile
    private var initError: String? = null

    @Volatile
    private var coreCallback: ICoreCallback? = null

    init {
        executor.execute { initializePython() }
    }

    override fun attach(cb: ICoreCallback?) {
        coreCallback = cb
        executor.execute {
            val callback = cb ?: return@execute
            try {
                runtime?.callAttr("attach_core", callback)
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo adjuntar el callback del core", e)
            }
        }
    }

    override fun startScript(
        pid: Int,
        moduleId: String?,
        scriptPath: String?,
        argsJson: String?,
        configJson: String?,
    ) {
        executor.execute {
            val rt = runtime
            if (rt == null) {
                reportState(pid, "CRASHED", initError ?: "Python runtime is not initialized")
                return@execute
            }
            try {
                rt.callAttr("run_script", pid, moduleId, scriptPath, argsJson, configJson ?: "{}")
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo iniciar el script $pid", e)
                reportState(pid, "CRASHED", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    override fun cancelScript(pid: Int) {
        executor.execute {
            try {
                runtime?.callAttr("cancel_script", pid)
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo cancelar el script $pid", e)
            }
        }
    }

    override fun interruptScript(pid: Int) {
        executor.execute {
            try {
                runtime?.callAttr("interrupt_script", pid)
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo interrumpir el script $pid", e)
            }
        }
    }

    override fun getProcessPid(): Int = Process.myPid()

    fun close() {
        executor.shutdownNow()
    }

    private fun initializePython() {
        try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(context))
            }
            val rt = Python.getInstance().getModule("hub_runtime")
            runtime = rt
            coreCallback?.let { rt.callAttr("attach_core", it) }
        } catch (t: Throwable) {
            initError = t.stackTraceToString()
            Log.e(TAG, "No se pudo inicializar Python", t)
        }
    }

    private fun reportState(pid: Int, state: String, detail: String) {
        try {
            coreCallback?.onState(pid, state, detail)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo reportar el estado del script $pid", e)
        }
    }

    private companion object {
        const val TAG = "WorkerBridge"
    }
}
