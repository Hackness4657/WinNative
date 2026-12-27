package com.winlator.cmod.runtime.display

/**
 * custom22 left GPU clocks and FPS targets alone at THERMAL_STATUS_SEVERE.
 * custom23/24 released the GPU max-clock lock and stepped the real-frame
 * ceiling down at SEVERE, which halved GPU MHz and base FPS in the same scene.
 *
 * Keep custom22 performance through SEVERE. Only CRITICAL and above may
 * release the clock lock or lower the FPS target.
 */
object ThermalPerfPolicy {
    const val STATUS_SEVERE = 3
    const val STATUS_CRITICAL = 4

    @JvmStatic
    fun releasesGpuClockLock(status: Int): Boolean = status >= STATUS_CRITICAL

    @JvmStatic
    fun allowsHeadroomFpsStepDown(status: Int): Boolean = status >= STATUS_CRITICAL

    @JvmStatic
    fun fpsCeilingForStatus(status: Int, headroomCeiling: Int): Int =
        if (allowsHeadroomFpsStepDown(status)) headroomCeiling.coerceAtLeast(0) else 0
}
