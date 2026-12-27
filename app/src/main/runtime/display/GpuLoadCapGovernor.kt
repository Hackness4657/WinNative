package com.winlator.cmod.runtime.display

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Closed-loop GPU usage-cap governor.
 *
 * Samples every 200 ms, keeps a 5-point 1 s moving average, tightens only when the
 * average exceeds target+3 (at most -10% per step), holds 1.5 s after each
 * adjustment, and relaxes only after 1.5 s continuously below target-5 (+5% per step).
 *
 * Load is expected to already be frequency-normalized:
 * busy% × cur_freq / max_clock_mhz.
 */
class GpuLoadCapGovernor(
    private val minGuardFps: Int = 18,
    private val idleReleaseMs: Long = 1500L,
    private val holdMs: Long = 1500L,
    private val windowSize: Int = 5,
) {
    data class Decision(
        val capFps: Int,
        val changed: Boolean,
        val averageLoad: Float,
        val timestampNs: Long,
    )

    private val samples = FloatArray(windowSize)
    private var sampleCount = 0
    private var sampleIndex = 0
    private var activeCap = 0
    private var lastAdjustMs = -1L
    private var belowSinceMs = -1L
    private var lastChangeNs = 0L

    val capFps: Int
        get() = activeCap

    val lastGuardTimestampNs: Long
        get() = lastChangeNs

    fun reset() {
        sampleCount = 0
        sampleIndex = 0
        activeCap = 0
        lastAdjustMs = -1L
        belowSinceMs = -1L
        lastChangeNs = 0L
        samples.fill(0f)
    }

    fun averageLoad(): Float {
        if (sampleCount <= 0) return -1f
        var sum = 0f
        for (i in 0 until sampleCount) sum += samples[i]
        return sum / sampleCount.toFloat()
    }

    fun tick(
        nowMs: Long,
        nowNs: Long,
        loadPercent: Float,
        targetCap: Int,
        sourceFps: Float,
        userFpsLimit: Int,
        framesActive: Boolean,
        lastFrameActiveMs: Long,
    ): Decision {
        if (targetCap <= 0) {
            val changed = activeCap != 0
            if (changed) {
                activeCap = 0
                lastChangeNs = nowNs
            }
            resetAverages()
            return Decision(0, changed, -1f, lastChangeNs)
        }

        if (!framesActive || lastFrameActiveMs <= 0L || nowMs - lastFrameActiveMs > idleReleaseMs) {
            val changed = activeCap != 0
            if (changed) {
                activeCap = 0
                lastChangeNs = nowNs
            }
            resetAverages()
            belowSinceMs = -1L
            return Decision(0, changed, loadPercent, lastChangeNs)
        }

        pushSample(loadPercent)
        val avg = averageLoad()
        if (sampleCount < windowSize) {
            return Decision(activeCap, false, avg, lastChangeNs)
        }
        val ceiling = if (userFpsLimit > 0) userFpsLimit else 240
        val holding = lastAdjustMs >= 0L && nowMs - lastAdjustMs < holdMs

        if (avg > targetCap + 3f) {
            belowSinceMs = -1L
            if (!holding) {
                val next =
                    if (activeCap == 0) {
                        val base =
                            when {
                                sourceFps >= 15f -> sourceFps
                                userFpsLimit > 0 -> userFpsLimit.toFloat()
                                else -> 60f
                            }
                        val denom = max(avg, (targetCap + 1).toFloat())
                        val proportional = (base * targetCap / denom).roundToInt()
                        min(proportional, base.roundToInt()).coerceIn(minGuardFps, ceiling)
                    } else {
                        val stepped = (activeCap * 0.90f).roundToInt()
                        max(minGuardFps, min(activeCap - 1, stepped))
                    }
                if (next != activeCap) {
                    activeCap = next
                    lastAdjustMs = nowMs
                    lastChangeNs = nowNs
                    return Decision(activeCap, true, avg, lastChangeNs)
                }
            }
            return Decision(activeCap, false, avg, lastChangeNs)
        }

        if (activeCap > 0 && avg < targetCap - 5f) {
            if (belowSinceMs < 0L) belowSinceMs = nowMs
            val sustained = nowMs - belowSinceMs >= holdMs
            if (sustained && !holding) {
                val stepped = max(activeCap + 1, (activeCap * 1.05f).roundToInt())
                val next = min(stepped, ceiling)
                val shouldRelease =
                    (userFpsLimit > 0 && next >= userFpsLimit) ||
                        (userFpsLimit == 0 && next >= max(sourceFps.roundToInt() + 6, 75) && avg < targetCap - 12f)
                if (shouldRelease) {
                    activeCap = 0
                    lastAdjustMs = nowMs
                    lastChangeNs = nowNs
                    belowSinceMs = -1L
                    return Decision(0, true, avg, lastChangeNs)
                }
                if (next != activeCap) {
                    activeCap = next
                    lastAdjustMs = nowMs
                    lastChangeNs = nowNs
                    belowSinceMs = nowMs
                    return Decision(activeCap, true, avg, lastChangeNs)
                }
            }
            return Decision(activeCap, false, avg, lastChangeNs)
        }

        belowSinceMs = -1L
        return Decision(activeCap, false, avg, lastChangeNs)
    }

    private fun pushSample(load: Float) {
        samples[sampleIndex] = load
        sampleIndex = (sampleIndex + 1) % windowSize
        if (sampleCount < windowSize) sampleCount++
    }

    private fun resetAverages() {
        sampleCount = 0
        sampleIndex = 0
        samples.fill(0f)
    }

    companion object {
        /** busy% × cur_freq / max_clock_mhz, or busy% when clocks are unavailable. */
        @JvmStatic
        fun normalizedLoad(busyPercent: Int, curMhz: Int, maxMhz: Int): Float {
            if (busyPercent < 0) return -1f
            if (curMhz > 0 && maxMhz > 0) {
                return (busyPercent.toFloat() * curMhz.toFloat() / maxMhz.toFloat()).coerceIn(0f, 100f)
            }
            return busyPercent.toFloat().coerceIn(0f, 100f)
        }
    }
}
