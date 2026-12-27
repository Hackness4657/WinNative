package com.winlator.cmod.runtime.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalControlTest {
    @Test
    fun headroomAbovePointEightFiveStepsDownAndHoldsThreeSeconds() {
        val ctl = ThermalHeadroomController()
        assertEquals(60, ctl.tick(0L, 0.90f, ThermalPerfPolicy.STATUS_CRITICAL))
        assertEquals(60, ctl.realFrameCeiling)
        assertEquals(60, ctl.tick(1000L, 0.92f, ThermalPerfPolicy.STATUS_CRITICAL))
        assertEquals(60, ctl.tick(2999L, 0.92f, ThermalPerfPolicy.STATUS_CRITICAL))
        assertEquals(45, ctl.tick(3000L, 0.92f, ThermalPerfPolicy.STATUS_CRITICAL))
    }

    @Test
    fun recoverRequiresFiveSecondsBelowPointSevenFive() {
        val ctl = ThermalHeadroomController()
        ctl.tick(0L, 0.90f, ThermalPerfPolicy.STATUS_CRITICAL)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(3000L, 0.70f, ThermalPerfPolicy.STATUS_CRITICAL)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(7999L, 0.70f, ThermalPerfPolicy.STATUS_CRITICAL)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(8000L, 0.70f, ThermalPerfPolicy.STATUS_CRITICAL)
        assertEquals(0, ctl.realFrameCeiling)
    }

    @Test
    fun midBandDoesNotChangeLevel() {
        val ctl = ThermalHeadroomController()
        ctl.tick(0L, 0.90f, ThermalPerfPolicy.STATUS_CRITICAL)
        assertEquals(60, ctl.tick(4000L, 0.80f, ThermalPerfPolicy.STATUS_CRITICAL))
    }

    @Test
    fun fallbackEngagesAtCriticalAndRestoresAfterTenSecondsCool() {
        val fb = ThermalStatusFallback()
        assertFalse(fb.onStatus(0L, 2))
        assertFalse(fb.onStatus(1000L, 3))
        assertTrue(fb.onStatus(2000L, 4))
        assertTrue(fb.onStatus(3000L, 2))
        assertTrue(fb.onStatus(4000L, 1))
        assertTrue(fb.onStatus(13999L, 1))
        assertFalse(fb.onStatus(14000L, 0))
    }

    @Test
    fun severeDoesNotStepHeadroomCeilingOrReleaseGpuFloor() {
        assertFalse(ThermalPerfPolicy.releasesGpuClockLock(ThermalPerfPolicy.STATUS_SEVERE))
        assertFalse(ThermalPerfPolicy.allowsHeadroomFpsStepDown(ThermalPerfPolicy.STATUS_SEVERE))
        assertEquals(0, ThermalPerfPolicy.fpsCeilingForStatus(ThermalPerfPolicy.STATUS_SEVERE, 15))
        val ctl = ThermalHeadroomController()
        assertEquals(0, ctl.tick(0L, 0.95f, ThermalPerfPolicy.STATUS_SEVERE))
        assertEquals(0, ctl.tick(4000L, 0.99f, ThermalPerfPolicy.STATUS_SEVERE))
        assertEquals(0, ctl.realFrameCeiling)
    }

    @Test
    fun criticalMayStepHeadroomCeiling() {
        assertTrue(ThermalPerfPolicy.releasesGpuClockLock(ThermalPerfPolicy.STATUS_CRITICAL))
        val ctl = ThermalHeadroomController()
        assertEquals(60, ctl.tick(0L, 0.90f, ThermalPerfPolicy.STATUS_CRITICAL))
    }
}
