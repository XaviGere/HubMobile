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

    @Test
    fun `miniapp bridge routes messages with the fixed session pid`() {
        var capturedPid: Int? = null
        var capturedJson: String? = null
        val bridge = MiniAppBridge(42) { pid, requestJson ->
            capturedPid = pid
            capturedJson = requestJson
            """{"jsonrpc":"2.0","id":"rpc-1","result":true}"""
        }
        val request = """{"jsonrpc":"2.0","id":"rpc-1","method":"sys.telemetry","params":{}}"""

        val response = bridge.handleMessage(request)

        assertEquals(42, capturedPid)
        assertEquals(request, capturedJson)
        assertTrue(JSONObject(response).getBoolean("result"))
    }

    @Test
    fun `miniapp bridge rejects attempts to choose process identity`() {
        var handlerCalled = false
        val bridge = MiniAppBridge(42) { _, _ ->
            handlerCalled = true
            """{"jsonrpc":"2.0","id":"rpc-1","result":true}"""
        }

        val response = JSONObject(
            bridge.handleMessage(
                """{"jsonrpc":"2.0","id":"rpc-1","method":"sys.telemetry","params":{},"pid":7}""",
            ),
        )

        assertFalse(handlerCalled)
        assertEquals(-32602, response.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `worker runScript is denied without invoke scripts permission`() {
        val (table, _, dispatcher) = newRuntime()
        val pid = table.register("panel_prueba", ProcessKind.APP, emptySet())

        val response = dispatcher.dispatch(
            pid,
            "worker.runScript",
            JSONObject().put("script_id", "heartbeat"),
        )

        assertEquals(-32001, response.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `worker runScript rejects an explicit module id parameter`() {
        val bus = InMemoryBus()
        val table = ProcessTable(bus)
        var runnerCalled = false
        val dispatcher = SyscallDispatcher(
            table,
            bus,
            telemetry,
            InMemoryKeyValueStore(),
            scriptRunner = object : ScriptRunner {
                override fun runScript(scriptId: String, argsJson: String): Int {
                    runnerCalled = true
                    return 99
                }
            },
        )
        val pid = table.register("panel_prueba", ProcessKind.APP, setOf("invoke_scripts"))

        val response = dispatcher.dispatch(
            pid,
            "worker.runScript",
            JSONObject()
                .put("script_id", "heartbeat")
                .put("module_id", "heartbeat"),
        )

        assertEquals(-32602, response.getJSONObject("error").getInt("code"))
        assertFalse(runnerCalled)
    }

    @Test
    fun `worker runScript returns the started process pid`() {
        val bus = InMemoryBus()
        val table = ProcessTable(bus)
        var receivedScriptId: String? = null
        var receivedArgs: String? = null
        val dispatcher = SyscallDispatcher(
            table,
            bus,
            telemetry,
            InMemoryKeyValueStore(),
            scriptRunner = object : ScriptRunner {
                override fun runScript(scriptId: String, argsJson: String): Int {
                    receivedScriptId = scriptId
                    receivedArgs = argsJson
                    return 77
                }
            },
        )
        val pid = table.register("panel_prueba", ProcessKind.APP, setOf("invoke_scripts"))

        val response = dispatcher.dispatch(
            pid,
            "worker.runScript",
            JSONObject()
                .put("script_id", "heartbeat")
                .put("args", JSONObject().put("origin", "panel")),
        )

        assertEquals(77, response.getJSONObject("result").getInt("pid"))
        assertEquals("heartbeat", receivedScriptId)
        assertEquals("""{"origin":"panel"}""", receivedArgs)
    }

    @Test
    fun `sys location returns fix after runtime permission is granted for a miniapp`() {
        val bus = InMemoryBus()
        val table = ProcessTable(bus)
        val provider = FakeLocationProvider(granted = false)
        var gatewayCalled = false
        val dispatcher = SyscallDispatcher(
            table,
            bus,
            telemetry,
            InMemoryKeyValueStore(),
            locationProvider = provider,
            locationPermissionGatewayForPid = {
                object : LocationPermissionGateway {
                    override fun requestLocationPermission(): Boolean {
                        gatewayCalled = true
                        provider.granted = true
                        return true
                    }
                }
            },
        )
        val pid = table.register("mapa_comercios", ProcessKind.APP, setOf("gps"))

        val response = dispatcher.dispatch(pid, "sys.location", null)
        val result = response.getJSONObject("result")

        assertTrue(gatewayCalled)
        assertEquals(-32.9468, result.getDouble("lat"), 0.000001)
        assertEquals(-60.6393, result.getDouble("lng"), 0.000001)
        assertEquals(8.0, result.getDouble("accuracy"), 0.001)
    }

    @Test
    fun `sys location does not request runtime permission for scripts`() {
        val bus = InMemoryBus()
        val table = ProcessTable(bus)
        val provider = FakeLocationProvider(granted = false)
        var gatewayCalled = false
        val dispatcher = SyscallDispatcher(
            table,
            bus,
            telemetry,
            InMemoryKeyValueStore(),
            locationProvider = provider,
            locationPermissionGatewayForPid = {
                object : LocationPermissionGateway {
                    override fun requestLocationPermission(): Boolean {
                        gatewayCalled = true
                        return false
                    }
                }
            },
        )
        val pid = table.register("heartbeat", ProcessKind.SCRIPT, setOf("gps"))

        val response = dispatcher.dispatch(pid, "sys.location", null)
        val error = response.getJSONObject("error")

        assertFalse(gatewayCalled)
        assertEquals(-32001, error.getInt("code"))
        assertEquals("location permission denied by user", error.getString("message"))
    }

    @Test
    fun `sys location is denied when runtime permission is rejected`() {
        val bus = InMemoryBus()
        val table = ProcessTable(bus)
        val provider = FakeLocationProvider(granted = false)
        val dispatcher = SyscallDispatcher(
            table,
            bus,
            telemetry,
            InMemoryKeyValueStore(),
            locationProvider = provider,
            locationPermissionGatewayForPid = {
                object : LocationPermissionGateway {
                    override fun requestLocationPermission(): Boolean = false
                }
            },
        )
        val pid = table.register("mapa_comercios", ProcessKind.APP, setOf("gps"))

        val response = dispatcher.dispatch(pid, "sys.location", null)
        val error = response.getJSONObject("error")

        assertEquals(-32001, error.getInt("code"))
        assertEquals("location permission denied by user", error.getString("message"))
    }

    private class FakeLocationProvider(
        var granted: Boolean,
    ) : LocationProvider {
        override fun hasLocationPermission(): Boolean = granted

        override fun getLocation(timeoutMillis: Long): LocationFix? {
            if (!granted) return null
            return LocationFix(latitude = -32.9468, longitude = -60.6393, accuracyMeters = 8.0f)
        }
    }

    @Test
    fun `bus listeners receive events only after subscribing to the topic`() {
        val bus = InMemoryBus()
        val table = ProcessTable(bus)
        val pid = table.register("panel_prueba", ProcessKind.APP, emptySet())
        val received = mutableListOf<BusEvent>()
        bus.registerListener(pid) { event -> received.add(event) }

        bus.publish(9, "other.topic", "ignored")
        assertTrue(received.isEmpty())

        bus.subscribe(pid, "sys.script.9.state")
        bus.publish(9, "sys.script.9.state", JSONObject().put("state", "RUNNING"))

        assertEquals(1, received.size)
        assertEquals("sys.script.9.state", received[0].topic)
    }
}
