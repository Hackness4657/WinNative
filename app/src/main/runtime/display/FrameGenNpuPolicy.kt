package com.winlator.cmod.runtime.display

/**
 * The saved NPU preference stays stored. The NPU path runs only on non-XR devices for LSFG 3.1
 * because even a 4 MB CDSP0 VTCM reservation starves Android XR hand tracking (npu-27.3.txt).
 */
object FrameGenNpuPolicy {
    @JvmStatic
    fun isSupportedOnDevice(isXr: Boolean): Boolean = !isXr

    @JvmStatic
    @JvmOverloads
    fun pathEnabled(preferenceOn: Boolean, model: String?, isXr: Boolean = false): Boolean =
        isSupportedOnDevice(isXr) && preferenceOn && model == "3.1"
}
