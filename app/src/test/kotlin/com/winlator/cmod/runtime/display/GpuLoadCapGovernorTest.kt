package com.winlator.cmod.runtime.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuLoadCapGovernorTest {
    @Test
    fun normalizedLoadScalesBusyByCurrentOverMaxClock() {
        assertEquals(40f, GpuLoadCapGovernor.normalizedLoad(80, 500, 1000), 0.01f)
        assertEquals(80f, GpuLoadCapGovernor.normalizedLoad(80, 0, 1000), 0.01f)
        assertEquals(-1f, GpuLoadCapGovernor.normalizedLoad(-1, 500, 1000), 0.01f)
    }

    @Test
    fun movingAverageNeedsFiveSamplesBeforeTighten() {
        val gov = GpuLoadCapGovernor()
        var now = 10_000L
        var ns = 10_000_000_000L
        repeat(4) {
            val d = tick(gov, now, ns, load = 95f, target = 80)
            assertEquals(0, d.capFps)
            now += 200L
            ns += 200_000_000L
        }
        val fifth = tick(gov, now, ns, load = 95f, target = 80)
        assertTrue(fifth.averageLoad > 83f)
        assertTrue(fifth.capFps > 0)
        assertTrue(fifth.changed)
    }

    @Test
    fun doesNotTightenInsideTargetPlusThreeDeadband() {
        val gov = GpuLoadCapGovernor()
        var now = 10_000L
        var ns = 10_000_000_000L
        repeat(8) {
            val d = tick(gov, now, ns, load = 82f, target = 80)
            assertEquals(0, d.capFps)
            now += 200L
            ns += 200_000_000L
        }
    }

    @Test
    fun tightenStepsAtMostTenPercentAndHolds() {
        val gov = GpuLoadCapGovernor()
        var now = 10_000L
        var ns = 10_000_000_000L
        var cap = 0
        repeat(5) {
            cap = tick(gov, now, ns, load = 96f, target = 80, sourceFps = 60f).capFps
            now += 200L
            ns += 200_000_000L
        }
        assertTrue(cap in 18..60)
        val firstCap = cap
        val held = tick(gov, now, ns, load = 96f, target = 80, sourceFps = 60f)
        assertEquals(firstCap, held.capFps)
        assertFalse(held.changed)

        now += 1500L
        ns += 1_500_000_000L
        val next = tick(gov, now, ns, load = 96f, target = 80, sourceFps = 60f)
        assertTrue(next.changed)
        assertTrue(next.capFps <= firstCap)
        val drop = firstCap - next.capFps
        assertTrue(drop <= maxOf(1, (firstCap * 0.10f).toInt() + 1))
    }

    @Test
    fun relaxRequiresFifteenHundredMsBelowTargetMinusFive() {
        val gov = GpuLoadCapGovernor()
        var now = 10_000L
        var ns = 10_000_000_000L
        repeat(5) {
            tick(gov, now, ns, load = 96f, target = 80, sourceFps = 50f)
            now += 200L
            ns += 200_000_000L
        }
        val engaged = gov.capFps
        assertTrue(engaged > 0)

        now += 1500L
        ns += 1_500_000_000L
        // Fill the 1 s moving-average window with low load before expecting a hold.
        repeat(5) {
            tick(gov, now, ns, load = 70f, target = 80, sourceFps = 50f)
            now += 200L
            ns += 200_000_000L
        }
        val heldCap = gov.capFps
        repeat(6) {
            val d = tick(gov, now, ns, load = 70f, target = 80, sourceFps = 50f)
            assertEquals(heldCap, d.capFps)
            now += 200L
            ns += 200_000_000L
        }
        now += 400L
        ns += 400_000_000L
        val relaxed = tick(gov, now, ns, load = 70f, target = 80, sourceFps = 50f)
        assertTrue(relaxed.capFps == 0 || relaxed.capFps > heldCap)
    }

    private fun tick(
        gov: GpuLoadCapGovernor,
        nowMs: Long,
        nowNs: Long,
        load: Float,
        target: Int,
        sourceFps: Float = 60f,
    ) = gov.tick(
        nowMs = nowMs,
        nowNs = nowNs,
        loadPercent = load,
        targetCap = target,
        sourceFps = sourceFps,
        userFpsLimit = 0,
        framesActive = true,
        lastFrameActiveMs = nowMs,
    )
}
