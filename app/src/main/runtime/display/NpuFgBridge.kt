package com.winlator.cmod.runtime.display

import android.content.Context
import com.winlator.cmod.runtime.display.lsfg.LosslessScaling
import java.io.File

object NpuFgBridge {
    init {
        System.loadLibrary("winlator")
    }

    @JvmStatic external fun nativeConfigure(skelDir: String, paramsDir: String, dllPath: String)
    @JvmStatic external fun nativeSetEnabled(enabled: Boolean)
    @JvmStatic external fun nativeActive(): Boolean
    @JvmStatic external fun nativeStatus(): String
    @JvmStatic external fun nativeLastNpuMs(): Float
    @JvmStatic external fun nativeLastGpuMs(): Float
    @JvmStatic external fun nativeGpuMsMeasured(): Boolean
    @JvmStatic external fun nativeEnabled(): Boolean

    @JvmStatic
    fun nativeEnabledSafe(): Boolean =
        try {
            nativeEnabled()
        } catch (_: Throwable) {
            false
        }

    @JvmStatic
    fun prepare(context: Context, enabled: Boolean) {
        val skelDir = File(context.filesDir, "npu")
        skelDir.mkdirs()
        val skel = File(skelDir, "libthorflow_skel.so")
        if (!skel.isFile) {
            try {
                context.assets.open("npu/libthorflow_skel.so").use { input ->
                    skel.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (_: Throwable) {
            }
        }
        val params = File(LosslessScaling.getStoreDir(context), "npu-params")
        params.mkdirs()
        val dll = File(LosslessScaling.getStoreDir(context), "Lossless.dll")
        nativeConfigure(skelDir.absolutePath, params.absolutePath, dll.absolutePath)
        nativeSetEnabled(enabled)
        NpuHudTelemetry.setPathActive(enabled)
    }
}
