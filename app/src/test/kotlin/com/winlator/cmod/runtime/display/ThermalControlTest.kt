package com.winlator.cmod.runtime.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalControlTest {
    @Test
    fun headroomAbovePointEightFiveStepsDownAndHoldsThreeSeconds() {
        val ctl = ThermalHeadroomController()
        assertEquals(60, ctl.tick(0L, 0.90f))
        assertEquals(60, ctl.realFrameCeiling)
        assertEquals(60, ctl.tick(1000L, 0.92f))
        assertEquals(60, ctl.tick(2999L, 0.92f))
        assertEquals(45, ctl.tick(3000L, 0.92f))
    }

    @Test
    fun recoverRequiresFiveSecondsBelowPointSevenFive() {
        val ctl = ThermalHeadroomController()
        ctl.tick(0L, 0.90f)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(3000L, 0.70f)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(7999L, 0.70f)
        assertEquals(60, ctl.realFrameCeiling)
        ctl.tick(8000L, 0.70f)
        assertEquals(0, ctl.realFrameCeiling)
    }

    @Test
    fun midBandDoesNotChangeLevel() {
        val ctl = ThermalHeadroomController()
        ctl.tick(0L, 0.90f)
        assertEquals(60, ctl.tick(4000L, 0.80f))
    }

    @Test
    fun fallbackEngagesAtSevereAndRestoresAfterTenSecondsCool() {
        val fb = ThermalStatusFallback()
        assertFalse(fb.onStatus(0L, 2))
        assertTrue(fb.onStatus(1000L, 3))
        assertTrue(fb.onStatus(2000L, 2))
        assertTrue(fb.onStatus(3000L, 1))
        assertTrue(fb.onStatus(12999L, 1))
        assertFalse(fb.onStatus(13000L, 0))
    }
}
