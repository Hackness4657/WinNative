package com.winlator.cmod.runtime.display

import com.winlator.cmod.runtime.display.wayland.WaylandCompositor
import com.winlator.cmod.runtime.system.NativePerfTuning

/** Pushes GPU-guard and thermal real-frame inputs into both LSFG pacer copies. */
object PacerInputs {
    @JvmStatic
    fun publish(gpuGuardFps: Int, gpuGuardTimestampNs: Long, thermalCeilingFps: Int, thermalTimestampNs: Long) {
        try {
            NativePerfTuning.nativeSetPacerInputs(
                gpuGuardFps,
                gpuGuardTimestampNs,
                thermalCeilingFps,
                thermalTimestampNs,
            )
        } catch (_: Throwable) {
        }
        try {
            WaylandCompositor.nativeSetPacerInputs(
                gpuGuardFps,
                gpuGuardTimestampNs,
                thermalCeilingFps,
                thermalTimestampNs,
            )
        } catch (_: Throwable) {
        }
    }
}
