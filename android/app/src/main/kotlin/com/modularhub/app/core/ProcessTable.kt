package com.modularhub.app.core

enum class ProcessKind {
    SCRIPT,
    APP,
}

enum class ProcessState {
    RUNNING,
    IDLE,
    CRASHED,
    STOPPED,
}

data class ProcessEntry(
    val pid: Int,
    val moduleId: String,
    val kind: ProcessKind,
    val permissions: Set<String>,
    var state: ProcessState,
    val startedAt: Long,
)

class ProcessTable(private val bus: InMemoryBus? = null) {
    private var nextPid = 1
    private val processes = linkedMapOf<Int, ProcessEntry>()

    @Synchronized
    fun register(
        moduleId: String,
        kind: ProcessKind,
        permissions: Set<String>,
        startedAt: Long = System.currentTimeMillis(),
    ): Int {
        val pid = nextPid++
        processes[pid] = ProcessEntry(
            pid = pid,
            moduleId = moduleId,
            kind = kind,
            permissions = permissions.toSet(),
            state = ProcessState.RUNNING,
            startedAt = startedAt,
        )
        return pid
    }

    @Synchronized
    fun unregister(pid: Int): Boolean {
        val removed = processes.remove(pid) != null
        if (removed) {
            bus?.unsubscribeAll(pid)
        }
        return removed
    }

    @Synchronized
    fun get(pid: Int): ProcessEntry? {
        return processes[pid]
    }

    @Synchronized
    fun list(): List<ProcessEntry> {
        return processes.values.map { it.copy(permissions = it.permissions.toSet()) }
    }

    @Synchronized
    fun updateState(pid: Int, state: ProcessState): Boolean {
        val entry = processes[pid] ?: return false
        entry.state = state
        return true
    }

    @Synchronized
    fun markScriptsCrashed(): List<ProcessEntry> {
        val crashed = mutableListOf<ProcessEntry>()
        for (entry in processes.values) {
            if (entry.kind == ProcessKind.SCRIPT && entry.state == ProcessState.RUNNING) {
                entry.state = ProcessState.CRASHED
                crashed.add(entry.copy())
            }
        }
        return crashed
    }
}
