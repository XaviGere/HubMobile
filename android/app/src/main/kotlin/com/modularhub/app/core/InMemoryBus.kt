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

class InMemoryBus {
    private val subscriptions = mutableMapOf<Int, MutableSet<String>>()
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
    }

    @Synchronized
    fun subscriptionsFor(pid: Int): Set<String> {
        return subscriptions[pid]?.toSet().orEmpty()
    }

    fun publish(sourcePid: Int, topic: String, payload: Any?): Boolean {
        return _events.tryEmit(BusEvent(sourcePid, topic, payload))
    }
}
