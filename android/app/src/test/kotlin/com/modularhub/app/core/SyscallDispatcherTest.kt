package com.modularhub.app.core

import com.modularhub.app.modules.InMemoryKeyValueStore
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
        return Triple(table, bus, SyscallDispatcher(table, bus, telemetry, InMemoryKeyValueStore()))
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

    @Test
    fun `kv namespaces are isolated by module id from pid`() {
        val (table, _, dispatcher) = newRuntime()
        val pidA = table.register("module_a", ProcessKind.SCRIPT, setOf("kv_storage"))
        val pidB = table.register("module_b", ProcessKind.SCRIPT, setOf("kv_storage"))

        dispatcher.dispatch(
            pidA,
            "kv.set",
            JSONObject().put("key", "count").put("value", 41),
        )
        val own = dispatcher.dispatch(pidA, "kv.get", JSONObject().put("key", "count"))
        val other = dispatcher.dispatch(pidB, "kv.get", JSONObject().put("key", "count"))

        assertEquals(41, own.getInt("result"))
        assertTrue(other.isNull("result"))
    }

    @Test
    fun `kv list returns only keys of the caller namespace`() {
        val (table, _, dispatcher) = newRuntime()
        val pidA = table.register("module_a", ProcessKind.SCRIPT, setOf("kv_storage"))
        val pidB = table.register("module_b", ProcessKind.SCRIPT, setOf("kv_storage"))
        dispatcher.dispatch(pidA, "kv.set", JSONObject().put("key", "alpha").put("value", 1))
        dispatcher.dispatch(pidA, "kv.set", JSONObject().put("key", "beta").put("value", 2))
        dispatcher.dispatch(pidB, "kv.set", JSONObject().put("key", "other").put("value", 3))

        val keys = dispatcher.dispatch(pidA, "kv.list", null).getJSONArray("result")

        assertEquals(2, keys.length())
        assertEquals("alpha", keys.getString(0))
        assertEquals("beta", keys.getString(1))
    }

    @Test
    fun `kv delete reports whether the key existed`() {
        val (table, _, dispatcher) = newRuntime()
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, setOf("kv_storage"))
        dispatcher.dispatch(pid, "kv.set", JSONObject().put("key", "count").put("value", 1))

        val deleted = dispatcher.dispatch(pid, "kv.delete", JSONObject().put("key", "count"))
        val missing = dispatcher.dispatch(pid, "kv.delete", JSONObject().put("key", "count"))

        assertTrue(deleted.getBoolean("result"))
        assertFalse(missing.getBoolean("result"))
    }

    @Test
    fun `kv rejects invalid keys and oversized values`() {
        val (table, _, dispatcher) = newRuntime()
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, setOf("kv_storage"))

        for (key in listOf("", "x".repeat(129))) {
            val response = dispatcher.dispatch(
                pid,
                "kv.set",
                JSONObject().put("key", key).put("value", 1),
            )
            assertEquals(-32602, response.getJSONObject("error").getInt("code"))
        }

        val oversized = dispatcher.dispatch(
            pid,
            "kv.set",
            JSONObject().put("key", "big").put("value", "x".repeat(256 * 1024)),
        )
        assertEquals(-32602, oversized.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `kv rejects an explicit module id namespace parameter`() {
        val (table, _, dispatcher) = newRuntime()
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, setOf("kv_storage"))

        val response = dispatcher.dispatch(
            pid,
            "kv.get",
            JSONObject().put("module_id", "other").put("key", "count"),
        )

        assertEquals(-32602, response.getJSONObject("error").getInt("code"))
    }
}
