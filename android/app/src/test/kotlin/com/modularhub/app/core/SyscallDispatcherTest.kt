package com.modularhub.app.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyscallDispatcherTest {
    private val telemetry = object : TelemetryProvider {
        override fun batteryPercent(): Int = 82
        override fun temperatureC(): Double = 34.5
        override fun powerRatio(): Double? = null
    }

    private fun newRuntime(): Triple<ProcessTable, InMemoryBus, SyscallDispatcher> {
        val bus = InMemoryBus()
        val table = ProcessTable(bus)
        return Triple(table, bus, SyscallDispatcher(table, bus, telemetry))
    }

    @Test
    fun `assigns incremental pids and releases them`() {
        val (table, _, _) = newRuntime()
        val first = table.register("heartbeat", ProcessKind.SCRIPT, emptySet())
        val second = table.register("panel_prueba", ProcessKind.APP, emptySet())

        assertEquals(1, first)
        assertEquals(2, second)
        assertTrue(table.unregister(first))
        assertNull(table.get(first))
        assertFalse(table.unregister(first))
        assertEquals(second, table.get(second)?.pid)
    }

    @Test
    fun `denies a method when the pid lacks its permission`() {
        val (table, _, dispatcher) = newRuntime()
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, emptySet())

        val response = dispatcher.dispatch(
            pid,
            "kv.set",
            JSONObject().put("key", "count").put("value", 1),
        )

        assertEquals(-32001, response.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `returns method not found for unknown methods`() {
        val (table, _, dispatcher) = newRuntime()
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, emptySet())

        val response = dispatcher.dispatch(pid, "does.not.exist", null)

        assertEquals(-32601, response.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `params cannot impersonate another module identity`() {
        val (table, _, dispatcher) = newRuntime()
        table.register("trusted_module", ProcessKind.SCRIPT, setOf("kv_storage"))
        val attackerPid = table.register("attacker", ProcessKind.SCRIPT, emptySet())

        val response = dispatcher.dispatch(
            attackerPid,
            "kv.get",
            JSONObject()
                .put("moduleId", "trusted_module")
                .put("key", "secret"),
        )

        assertEquals(-32001, response.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `unregister cleans bus subscriptions`() {
        val (table, bus, _) = newRuntime()
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, emptySet())
        bus.subscribe(pid, "telemetry")

        assertEquals(setOf("telemetry"), bus.subscriptionsFor(pid))
        assertTrue(table.unregister(pid))
        assertTrue(bus.subscriptionsFor(pid).isEmpty())
    }

    @Test
    fun `telemetry does not require permissions`() {
        val (table, _, dispatcher) = newRuntime()
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, emptySet())

        val response = dispatcher.dispatch(pid, "sys.telemetry", null)
        val result = response.getJSONObject("result")

        assertEquals(82, result.getInt("battery_percent"))
        assertEquals(34.5, result.getDouble("temperature_c"), 0.001)
        assertTrue(result.isNull("power_ratio"))
    }

    @Test
    fun `bus publish validates params`() {
        val (table, _, dispatcher) = newRuntime()
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, emptySet())

        val response = dispatcher.dispatch(pid, "bus.publish", JSONObject().put("topic", ""))

        assertEquals(-32602, response.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `unknown pid is permission denied`() {
        val (_, _, dispatcher) = newRuntime()

        val response = dispatcher.dispatch(999, "sys.telemetry", null)

        assertEquals(-32001, response.getJSONObject("error").getInt("code"))
    }
}
