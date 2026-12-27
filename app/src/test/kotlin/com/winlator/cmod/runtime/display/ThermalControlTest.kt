package com.winlator.cmod.runtime.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalControlTest {
    @Test
    fun headroomAbovePointEightFiveStepsDownAndHoldsThreeSeconds() {
        val ctl = ThermalHeadroomController()
        assertEquals(60, ctl.tick(0L, 0.90f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true))
        assertEquals(60, ctl.realFrameCeiling)
        assertEquals(60, ctl.tick(1000L, 0.92f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true))
        assertEquals(60, ctl.tick(2999L, 0.92f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true))
        assertEquals(45, ctl.tick(3000L, 0.92f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true))
    }

    @Test
    fun recoverRequiresFiveSecondsBelowPointSevenFive() {
        val ctl = ThermalHeadroomController()
        ctl.tick(0L, 0.90f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(3000L, 0.70f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(7999L, 0.70f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(8000L, 0.70f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true)
        assertEquals(0, ctl.realFrameCeiling)
    }

    @Test
    fun midBandDoesNotChangeLevel() {
        val ctl = ThermalHeadroomController()
        ctl.tick(0L, 0.90f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true)
        assertEquals(60, ctl.tick(4000L, 0.80f, ThermalPerfPolicy.STATUS_CRITICAL, controllerEnabled = true))
    }

    @Test
    fun fallbackEngagesAtCriticalOnlyWhenControllerEnabled() {
        val fb = ThermalStatusFallback()
        assertFalse(fb.onStatus(0L, 2, controllerEnabled = true))
        assertFalse(fb.onStatus(1000L, 3, controllerEnabled = true))
        assertTrue(fb.onStatus(2000L, 4, controllerEnabled = true))
        assertTrue(fb.onStatus(3000L, 2, controllerEnabled = true))
        assertTrue(fb.onStatus(4000L, 1, controllerEnabled = true))
        assertTrue(fb.onStatus(13999L, 1, controllerEnabled = true))
        assertFalse(fb.onStatus(14000L, 0, controllerEnabled = true))
    }

    @Test
    fun settingOffMatchesCustom22PolicyAtEveryThermalStatus() {
        val ctl = ThermalHeadroomController()
        val fb = ThermalStatusFallback()
        for (status in 0..6) {
            assertTrue(
                "status $status with controller off must match custom22",
                ThermalPerfPolicy.matchesCustom22Policy(controllerEnabled = false, status = status),
            )
            assertFalse(ThermalPerfPolicy.releasesGpuClockLock(controllerEnabled = false, status = status))
            assertEquals(0, ThermalPerfPolicy.fpsCeilingForStatus(false, status, 15))
            assertEquals(0, ctl.tick(status * 4000L, 0.99f, status, controllerEnabled = false))
            assertFalse(fb.onStatus(status * 1000L, status, controllerEnabled = false))
        }
    }

    @Test
    fun settingOnStillLeavesSevereAtCustom22Floor() {
        assertFalse(ThermalPerfPolicy.releasesGpuClockLock(controllerEnabled = true, status = 3))
        assertEquals(0, ThermalPerfPolicy.fpsCeilingForStatus(true, 3, 15))
        assertTrue(ThermalPerfPolicy.releasesGpuClockLock(controllerEnabled = true, status = 4))
    }
}
