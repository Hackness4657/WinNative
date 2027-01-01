package com.winlator.cmod.runtime.display

import android.content.Context
import android.util.Log
import com.winlator.cmod.runtime.display.lsfg.LosslessScaling
import com.winlator.cmod.runtime.system.PerformanceTuningPolicy
import java.io.File

object NpuFgBridge {
    private const val TAG = "NpuFgBridge"
    private const val SKEL_ASSET = "npu/libthorflow_skel.so"

    init {
        System.loadLibrary("winlator")
    }

    @JvmStatic external fun nativeConfigure(skelDir: String, paramsDir: String, dllPath: String)
    @JvmStatic external fun nativeSetEnabled(enabled: Boolean)
    @JvmStatic external fun nativeSetXrMode(isXr: Boolean)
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
    fun releaseSession() {
        try {
            nativeSetEnabled(false)
        } catch (_: Throwable) {
        }
        NpuHudTelemetry.setPathActive(false)
    }

    @JvmStatic
    fun prepare(context: Context, enabled: Boolean) {
        val isXr = PerformanceTuningPolicy.isAndroidXrDevice(context)
        nativeSetXrMode(isXr)
        if (!enabled || !FrameGenNpuPolicy.isSupportedOnDevice(isXr)) {
            nativeSetEnabled(false)
            NpuHudTelemetry.setPathActive(false)
            return
        }
        val skelDir = File(context.filesDir, "npu")
        skelDir.mkdirs()
        val skel = File(skelDir, "libthorflow_skel.so")
        syncSkelAsset(context, skel)
        val params = File(LosslessScaling.getStoreDir(context), "npu-params")
        params.mkdirs()
        val dll = File(LosslessScaling.getStoreDir(context), "Lossless.dll")
        nativeConfigure(skelDir.absolutePath, params.absolutePath, dll.absolutePath)
        nativeSetEnabled(true)
        NpuHudTelemetry.setPathActive(true)
    }

    private fun syncSkelAsset(context: Context, skel: File) {
        try {
            val expectedLen =
                try {
                    context.assets.openFd(SKEL_ASSET).use { it.length }
                } catch (_: Throwable) {
                    -1L
                }
            if (skel.isFile && skel.length() > 0L && (expectedLen <= 0L || skel.length() == expectedLen)) {
                return
            }
            val tmp = File(skel.parentFile, "${skel.name}.tmp")
            context.assets.open(SKEL_ASSET).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!tmp.renameTo(skel)) {
                tmp.copyTo(skel, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to extract $SKEL_ASSET", t)
        }
    }
}
