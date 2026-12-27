package com.winlator.cmod.runtime.display

/**
 * Preventive thermal controller driven by PowerManager.getThermalHeadroom(10).
 *
 * headroom > 0.85 steps the real-frame ceiling down one level;
 * headroom < 0.75 sustained 5 s steps it up one level;
 * each level is held at least 3 s.
 *
 * Levels are real-frame ceilings: 0 (none), 60, 45, 40, 30, 20, 15.
 */
class ThermalHeadroomController(
    private val holdMs: Long = 3000L,
    private val recoverSustainMs: Long = 5000L,
) {
    private val ceilings = intArrayOf(0, 60, 45, 40, 30, 20, 15)

    var level: Int = 0
        private set

    private var lastChangeMs = -1L
    private var recoverSinceMs = 0L

    val realFrameCeiling: Int
        get() = ceilings[level.coerceIn(0, ceilings.lastIndex)]

    fun reset() {
        level = 0
        lastChangeMs = -1L
        recoverSinceMs = 0L
    }

    fun tick(
        nowMs: Long,
        headroom: Float,
        thermalStatus: Int = ThermalPerfPolicy.STATUS_CRITICAL,
        controllerEnabled: Boolean = true,
    ): Int {
        if (!ThermalPerfPolicy.allowsHeadroomFpsStepDown(controllerEnabled, thermalStatus)) {
            reset()
            return 0
        }
        if (headroom.isNaN() || headroom < 0f) {
            recoverSinceMs = 0L
            return realFrameCeiling
        }

        val held = lastChangeMs >= 0L && nowMs - lastChangeMs < holdMs

        if (headroom > 0.85f) {
            recoverSinceMs = 0L
            if (!held && level < ceilings.lastIndex) {
                level++
                lastChangeMs = nowMs
            }
            return realFrameCeiling
        }

        if (headroom < 0.75f) {
            if (recoverSinceMs == 0L) recoverSinceMs = nowMs
            if (!held && level > 0 && nowMs - recoverSinceMs >= recoverSustainMs) {
                level--
                lastChangeMs = nowMs
                recoverSinceMs = nowMs
            }
            return realFrameCeiling
        }

        recoverSinceMs = 0L
        return realFrameCeiling
    }
}

/**
 * Fallback thermal-status gate.
 *
 * status >= 4 (CRITICAL) engages fallback; restore only after status <= 1 for 10 s.
 * SEVERE (3) keeps custom22 clocks and FPS targets.
 */
class ThermalStatusFallback(
    private val restoreHoldMs: Long = 10_000L,
) {
    var engaged: Boolean = false
        private set

    private var coolSinceMs = 0L

    fun reset() {
        engaged = false
        coolSinceMs = 0L
    }

    fun onStatus(nowMs: Long, status: Int, controllerEnabled: Boolean = true): Boolean {
        if (!controllerEnabled) {
            engaged = false
            coolSinceMs = 0L
            return false
        }
        if (ThermalPerfPolicy.releasesGpuClockLock(true, status)) {
            engaged = true
            coolSinceMs = 0L
            return true
        }
        if (!engaged) return false
        if (status in 0..1) {
            if (coolSinceMs == 0L) coolSinceMs = nowMs
            if (nowMs - coolSinceMs >= restoreHoldMs) {
                engaged = false
                coolSinceMs = 0L
                return false
            }
        } else {
            coolSinceMs = 0L
        }
        return engaged
    }
}
