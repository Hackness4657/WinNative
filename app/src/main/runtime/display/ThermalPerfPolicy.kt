package com.winlator.cmod.runtime.display

/**
 * custom22 never released the GPU clock lock or stepped an FPS ceiling from
 * thermal status. The custom23 thermal controller may do that only when the
 * user turns it on, and only at CRITICAL or above.
 *
 * Default (controllerEnabled = false) is custom22 policy at every status 0..6.
 */
object ThermalPerfPolicy {
    const val STATUS_SEVERE = 3
    const val STATUS_CRITICAL = 4

    @JvmStatic
    fun releasesGpuClockLock(controllerEnabled: Boolean, status: Int): Boolean =
        controllerEnabled && status >= STATUS_CRITICAL

    @JvmStatic
    fun allowsHeadroomFpsStepDown(controllerEnabled: Boolean, status: Int): Boolean =
        controllerEnabled && status >= STATUS_CRITICAL

    @JvmStatic
    fun fpsCeilingForStatus(controllerEnabled: Boolean, status: Int, headroomCeiling: Int): Int =
        if (allowsHeadroomFpsStepDown(controllerEnabled, status)) headroomCeiling.coerceAtLeast(0) else 0

    @JvmStatic
    fun matchesCustom22Policy(controllerEnabled: Boolean, status: Int): Boolean {
        if (status < 0 || status > 6) return false
        return !releasesGpuClockLock(controllerEnabled, status) &&
            fpsCeilingForStatus(controllerEnabled, status, 15) == 0
    }
}

/** Live overlay bits: who is throttling, and whether the GPU clock lock is held. */
object SessionPerfOverlayState {
    @JvmField @Volatile var thermalControllerEnabled: Boolean = false
    @JvmField @Volatile var winNativeThrottling: Boolean = false
    @JvmField @Volatile var gpuClockLockHeld: Boolean = false
}
