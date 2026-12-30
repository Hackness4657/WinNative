package com.winlator.cmod.runtime.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NpuHudTelemetryTest {
    private class FakeSysfs(
        private val values: Map<String, String>,
        private val presentUnreadable: Set<String> = emptySet(),
    ) : NpuHudTelemetry.SysfsReader {
        override fun exists(path: String): Boolean = values.containsKey(path) || presentUnreadable.contains(path)

        override fun read(path: String): String? = values[path]

        override fun listDevfreq(): List<String> = emptyList()
    }

    @Test
    fun unavailableNodesRenderNaAndNeverZero() {
        val reading = NpuHudTelemetry.probeClock(FakeSysfs(emptyMap()))
        assertFalse(reading.available)
        assertNull(reading.mhz)
        assertEquals("n/a", NpuHudTelemetry.formatClock(reading))
        assertEquals("absent", reading.reason)
        NpuHudTelemetry.setPathActive(false)
        assertEquals("n/a (off)", NpuHudTelemetry.formatLoad(null))
    }

    @Test
    fun unreadableNodeIsNaNotZero() {
        val reading =
            NpuHudTelemetry.probeClock(
                FakeSysfs(emptyMap(), presentUnreadable = setOf("/sys/kernel/npu/npu_clock")),
            )
        assertEquals("n/a", NpuHudTelemetry.formatClock(reading))
        assertEquals("unreadable", reading.reason)
        assertNull(reading.sourcePath)
    }

    @Test
    fun frequencyIsShownOnlyWhenItCameFromAReadableNode() {
        val missing = NpuHudTelemetry.ClockReading(mhz = 1200, label = "NPU", reason = "", sourcePath = null)
        assertFalse(missing.available)
        assertEquals("n/a", NpuHudTelemetry.formatClock(missing))

        val zero = NpuHudTelemetry.ClockReading(mhz = 0, label = "NPU", reason = "", sourcePath = "/sys/kernel/npu/npu_clock")
        assertFalse(zero.available)
        assertEquals("n/a", NpuHudTelemetry.formatClock(zero))

        val real =
            NpuHudTelemetry.probeClock(
                FakeSysfs(mapOf("/sys/kernel/npu/npu_clock" to "1450000")),
            )
        assertTrue(real.available)
        assertEquals(1450, real.mhz)
        assertEquals("/sys/kernel/npu/npu_clock", real.sourcePath)
        assertEquals("1450", NpuHudTelemetry.formatClock(real))
        assertEquals("NPU", real.label)
    }

    @Test
    fun cdspL3NodeIsNotLabeledAsNpuClock() {
        val reading =
            NpuHudTelemetry.probeClock(
                FakeSysfs(mapOf("/sys/class/devfreq/soc:qcom,cdsp-cdsp-l3-lat/cur_freq" to "300000")),
            )
        assertTrue(reading.available)
        assertEquals("CDSP L3", reading.label)
        assertEquals("300", NpuHudTelemetry.formatClock(reading))
        assertEquals("MHz L3", NpuHudTelemetry.clockUnit(reading))
    }

    @Test
    fun realNpuNodeWinsOverCdspL3() {
        val reading =
            NpuHudTelemetry.probeClock(
                FakeSysfs(
                    mapOf(
                        "/sys/class/devfreq/soc:qcom,cdsp-cdsp-l3-lat/cur_freq" to "300000",
                        "/sys/class/npu/npu0/freq" to "980000",
                    ),
                ),
            )
        assertEquals("NPU", reading.label)
        assertEquals(980, reading.mhz)
        assertEquals("/sys/class/npu/npu0/freq", reading.sourcePath)
    }

    @Test
    fun diagnosticLineNeverPrintsZeroForUnmeasuredOrInactiveSources() {
        val off = NpuHudTelemetry.formatDiag("off", false, 0f, false, false, 0f)
        assertEquals("npu fg: off  npu n/a (inactive)  gpu n/a (off)", off)
        assertFalse(off.contains("0.0"))
        assertEquals("n/a (off)", NpuHudTelemetry.formatLoadCell(false, null))
        assertEquals("n/a (no sample)", NpuHudTelemetry.formatLoadCell(true, null))
        assertEquals("n/a (inactive)", NpuHudTelemetry.formatNpuMs(false, 0f))
        assertEquals("n/a (no sample)", NpuHudTelemetry.formatNpuMs(true, 0f))
        assertEquals("n/a (unmeasured)", NpuHudTelemetry.formatGpuMs(true, false, 0f))
        assertEquals("4.2 ms", NpuHudTelemetry.formatGpuMs(true, true, 4.2f))
        assertEquals("3.1 ms", NpuHudTelemetry.formatNpuMs(true, 3.1f))
    }

    @Test
    fun appDutyCycleIsNullUntilThePathRecordsASpan() {
        NpuHudTelemetry.setPathActive(false)
        assertNull(NpuHudTelemetry.appUsagePercent(1_000L))
        NpuHudTelemetry.setPathActive(true)
        assertNull(NpuHudTelemetry.appUsagePercent(1_000L))
        NpuHudTelemetry.setPathActive(false)
    }
}
