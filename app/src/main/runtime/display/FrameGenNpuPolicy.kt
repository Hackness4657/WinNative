package com.winlator.cmod.runtime.display

/** The saved NPU preference stays stored. The NPU path runs only for LSFG 3.1. */
object FrameGenNpuPolicy {
    @JvmStatic
    fun pathEnabled(preferenceOn: Boolean, model: String?): Boolean =
        preferenceOn && model == "3.1"
}
