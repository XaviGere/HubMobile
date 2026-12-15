package com.modularhub.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogLogicTest {
    private fun global(
        ram: Double = 400.0,
        temp: Double = 42.0,
        ratio: Double = 2.5,
        grace: Long = 60,
        action: String = "warn",
    ) = GlobalThresholds(ram, temp, ratio, grace, action)

    private fun module(
        id: String,
        useGlobal: Boolean = true,
        ram: Double? = null,
        temp: Double? = null,
        ratio: Double? = null,
    ) = ModuleThresholdInput(id, "SCRIPT", useGlobal, ram, temp, ratio)

    // ---- Normalización de corriente ----

    @Test
    fun `corriente en microamperios con signo negativo se normaliza a mA positivos`() {
        assertEquals(320.0, CurrentNormalizer.normalizeDischargeMa(-320_000L)!!, 0.001)
    }

    @Test
    fun `corriente en microamperios positiva se normaliza igual`() {
        assertEquals(500.0, CurrentNormalizer.normalizeDischargeMa(500_000L)!!, 0.001)
    }

    @Test
    fun `corriente ya en miliamperios se conserva`() {
        assertEquals(450.0, CurrentNormalizer.normalizeDischargeMa(450L)!!, 0.001)
    }

    @Test
    fun `corriente nula o cero devuelve null`() {
        assertNull(CurrentNormalizer.normalizeDischargeMa(null))
        assertNull(CurrentNormalizer.normalizeDischargeMa(0L))
    }

    // ---- Herencia de umbrales ----

    @Test
    fun `modulo con useGlobal hereda el umbral global`() {
        val eff = resolveThresholds(global(), module("a", useGlobal = true, temp = 38.0))
        assertEquals(42.0, eff.maxTempC, 0.001)
    }

    @Test
    fun `override de modulo pisa el global cuando no usa global`() {
        val eff = resolveThresholds(global(), module("a", useGlobal = false, temp = 38.0))
        assertEquals(38.0, eff.maxTempC, 0.001)
        // Las métricas sin override caen al global.
        assertEquals(400.0, eff.maxRamMb, 0.001)
        assertEquals(2.5, eff.maxPowerRatio, 0.001)
    }

    // ---- Grace period ----

    @Test
    fun `umbral superado sin cumplir grace no genera violacion`() {
        val decider = WatchdogDecider { global(grace = 60) }
        val sample = WatchdogSample(workerPssMb = 100.0, tempC = 45.0, currentMa = 100.0, baselineMa = 100.0)
        val decision = decider.evaluate(sample, listOf(module("a")), nowMs = 1_000)
        assertTrue(decision.violations.isEmpty())
    }

    @Test
    fun `umbral superado sostenido mas que grace genera violacion`() {
        val decider = WatchdogDecider { global(grace = 60) }
        val sample = WatchdogSample(workerPssMb = 100.0, tempC = 45.0, currentMa = 100.0, baselineMa = 100.0)
        val modules = listOf(module("a"))
        decider.evaluate(sample, modules, nowMs = 0)
        val decision = decider.evaluate(sample, modules, nowMs = 61_000)
        assertEquals(1, decision.violations.count { it.metric == "temp" })
        assertEquals("warn", decision.violations.first { it.metric == "temp" }.action)
    }

    @Test
    fun `la ventana de gracia se reinicia si el valor vuelve bajo el umbral`() {
        val decider = WatchdogDecider { global(grace = 60) }
        val hot = WatchdogSample(100.0, 45.0, 100.0, 100.0)
        val cool = WatchdogSample(100.0, 38.0, 100.0, 100.0)
        val modules = listOf(module("a"))
        decider.evaluate(hot, modules, nowMs = 0)
        decider.evaluate(cool, modules, nowMs = 30_000) // se enfría: reset
        val decision = decider.evaluate(hot, modules, nowMs = 70_000)
        // Pasaron 70 s desde el inicio pero sólo 40 s continuos: sin violación.
        assertTrue(decision.violations.none { it.metric == "temp" })
    }

    // ---- RAM hard limit ----

    @Test
    fun `ram del worker sobre el hard limit mata el proceso sin gracia`() {
        val decider = WatchdogDecider { global(ram = 400.0, grace = 60) }
        val sample = WatchdogSample(workerPssMb = 450.0, tempC = 30.0, currentMa = 100.0, baselineMa = 100.0)
        val decision = decider.evaluate(sample, listOf(module("a")), nowMs = 0)
        assertTrue(decision.workerHardKill)
    }

    @Test
    fun `ram del worker bajo el limite no mata el proceso`() {
        val decider = WatchdogDecider { global(ram = 400.0) }
        val sample = WatchdogSample(workerPssMb = 399.0, tempC = 30.0, currentMa = 100.0, baselineMa = 100.0)
        assertFalse(decider.evaluate(sample, listOf(module("a")), nowMs = 0).workerHardKill)
    }

    // ---- Ratio de consumo ----

    @Test
    fun `power ratio usa la linea base y se omite sin baseline`() {
        val withBase = WatchdogSample(100.0, 30.0, currentMa = 300.0, baselineMa = 100.0)
        assertEquals(3.0, withBase.powerRatio!!, 0.001)
        val noBase = WatchdogSample(100.0, 30.0, currentMa = 300.0, baselineMa = 0.0)
        assertNull(noBase.powerRatio)
    }

    @Test
    fun `violacion de consumo respeta el override individual del modulo`() {
        val decider = WatchdogDecider { global(ratio = 2.5, grace = 10) }
        // Ratio real 2.2x: no viola el global (2.5) pero sí el override de "b" (2.0).
        val sample = WatchdogSample(100.0, 30.0, currentMa = 220.0, baselineMa = 100.0)
        val modules = listOf(
            module("a", useGlobal = true),
            module("b", useGlobal = false, ratio = 2.0),
        )
        decider.evaluate(sample, modules, nowMs = 0)
        val decision = decider.evaluate(sample, modules, nowMs = 11_000)
        val powerViolations = decision.violations.filter { it.metric == "power" }
        assertEquals(1, powerViolations.size)
        assertEquals("b", powerViolations.first().moduleId)
    }

    // ---- Línea base EMA ----

    @Test
    fun `baseline tracker arranca en la primera muestra y converge`() {
        val tracker = BaselineTracker(initialMa = 0.0, alpha = 0.5)
        assertEquals(200.0, tracker.update(200.0), 0.001)
        val next = tracker.update(300.0)
        assertEquals(250.0, next, 0.001)
    }
}
