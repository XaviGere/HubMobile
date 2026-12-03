package com.modularhub.app.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.channels.BufferOverflow

data class BusEvent(
    val sourcePid: Int,
    val topic: String,
    val payload: Any?,
    val tsMillis: Long = System.currentTimeMillis(),
)

fun interface BusEventListener {
    fun onBusEvent(event: BusEvent)
}

class InMemoryBus {
    private val subscriptions = mutableMapOf<Int, MutableSet<String>>()
    private val listeners = mutableMapOf<Int, BusEventListener>()
    private val _events = MutableSharedFlow<BusEvent>(
        replay = 0,
        extraBufferCapacity = 1024,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<BusEvent> = _events

    @Synchronized
    fun subscribe(pid: Int, topic: String) {
        subscriptions.getOrPut(pid) { mutableSetOf() }.add(topic)
    }

    @Synchronized
    fun unsubscribe(pid: Int, topic: String) {
        subscriptions[pid]?.remove(topic)
        if (subscriptions[pid]?.isEmpty() == true) {
            subscriptions.remove(pid)
        }
    }

    @Synchronized
    fun unsubscribeAll(pid: Int) {
        subscriptions.remove(pid)
        listeners.remove(pid)
    }

    @Synchronized
    fun registerListener(pid: Int, listener: BusEventListener) {
        listeners[pid] = listener
    }

    @Synchronized
    fun unregisterListener(pid: Int) {
        listeners.remove(pid)
    }

    @Synchronized
    fun subscriptionsFor(pid: Int): Set<String> {
        return subscriptions[pid]?.toSet().orEmpty()
    }

    fun publish(sourcePid: Int, topic: String, payload: Any?): Boolean {
        val event = BusEvent(sourcePid, topic, payload)
        val targets = synchronized(this) {
            subscriptions.entries.mapNotNull { (pid, topics) ->
                if (topic in topics) listeners[pid] else null
            }
        }
        val emitted = _events.tryEmit(event)
        for (listener in targets) {
            listener.onBusEvent(event)
        }
        return emitted
    }
}
