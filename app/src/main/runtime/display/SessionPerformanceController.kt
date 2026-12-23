package com.winlator.cmod.runtime.display

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.winlator.cmod.runtime.system.NativePerfTuning
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SessionPerformanceController(private val activity: Activity) {
    companion object {
        private const val TAG = "SessionPerfController"
        private const val TARGET_BOOST_NICE = -8
        private const val GPU_REFRESH_INTERVAL_MS = 250L
        private const val CPU_SWEEP_INTERVAL_MS = 2000L
    }

    val sustainedPerformanceSupported: Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isSustainedPerformanceModeSupported == true
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }

    val adrenoGpuAvailable: Boolean =
        try {
            NativePerfTuning.nativeIsAdrenoAvailable()
        } catch (_: Throwable) {
            false
        }

    val allCoreMask: Long =
        try {
            NativePerfTuning.nativeDetectAllCoreMask()
        } catch (_: Throwable) {
            0L
        }

    val bigCoreMask: Long =
        try {
            NativePerfTuning.nativeDetectBigCoreMask()
        } catch (_: Throwable) {
            allCoreMask
        }

    val bigCoreCount: Int = java.lang.Long.bitCount(bigCoreMask)
    val totalCoreCount: Int = java.lang.Long.bitCount(allCoreMask)

    private val stopped = AtomicBoolean(false)
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "SessionPerfTuning").apply { isDaemon = true }
        }

    @Volatile private var sustainedActive = false
    @Volatile private var priorityBoostActive = false
    @Volatile private var preferBigCoresActive = false
    @Volatile private var gpuMaxClockActive = false

    private var gpuRefreshTask: ScheduledFuture<*>? = null
    private var cpuSweepTask: ScheduledFuture<*>? = null

    fun applyLive(
        sustainedMode: Boolean,
        threadPriorityBoost: Boolean,
        preferBigCores: Boolean,
        lockGpuMaxClock: Boolean,
    ) {
        if (stopped.get()) return

        val wantSustained = sustainedMode && sustainedPerformanceSupported
        if (wantSustained != sustainedActive) {
            sustainedActive = wantSustained
            applySustainedOnUi(wantSustained)
        }

        val prevPriority = priorityBoostActive
        val prevBigCores = preferBigCoresActive
        val prevGpuLock = gpuMaxClockActive

        priorityBoostActive = threadPriorityBoost
        preferBigCoresActive = preferBigCores
        gpuMaxClockActive = lockGpuMaxClock && adrenoGpuAvailable

        try {
            executor.execute {
                if (stopped.get()) return@execute

                // GPU max clock (Adreno KGSL PWR_MAX + adrenotools turbo, no root)
                if (gpuMaxClockActive != prevGpuLock) {
                    try {
                        NativePerfTuning.nativeSetGpuMaxClock(gpuMaxClockActive)
                    } catch (t: Throwable) {
                        Log.w(TAG, "nativeSetGpuMaxClock($gpuMaxClockActive) failed", t)
                    }
                }

                // CPU priority boost & Big-core affinity (no root, own-UID processes/threads)
                val needPriorityChange = priorityBoostActive || prevPriority
                val needAffinityChange = preferBigCoresActive || prevBigCores
                if (needPriorityChange || needAffinityChange) {
                    try {
                        val targetNice = if (priorityBoostActive) TARGET_BOOST_NICE else 0
                        val targetMask = if (preferBigCoresActive) bigCoreMask else allCoreMask
                        NativePerfTuning.nativeApplySessionCpuTuning(
                            needPriorityChange,
                            targetNice,
                            needAffinityChange,
                            targetMask,
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "nativeApplySessionCpuTuning failed", t)
                    }
                }

                updateMaintenanceTimersLocked()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to schedule live performance apply", t)
        }
    }

    fun readLiveGpuClockMhz(): Int =
        try {
            com.winlator.cmod.runtime.system.KgslGpuClockReader.readGpuClockMhz().coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }

    fun stopAndRevert() {
        if (!stopped.compareAndSet(false, true)) return

        try {
            com.winlator.cmod.runtime.system.KgslGpuClockReader.release()
        } catch (_: Throwable) {
        }

        val wasSustained = sustainedActive
        val wasPriority = priorityBoostActive
        val wasBigCores = preferBigCoresActive
        val wasGpuLock = gpuMaxClockActive

        sustainedActive = false
        priorityBoostActive = false
        preferBigCoresActive = false
        gpuMaxClockActive = false

        if (wasSustained) {
            applySustainedOnUi(false)
        }

        try {
            gpuRefreshTask?.cancel(false)
            gpuRefreshTask = null
            cpuSweepTask?.cancel(false)
            cpuSweepTask = null
        } catch (_: Throwable) {
        }

        try {
            executor.execute {
                if (wasGpuLock) {
                    try {
                        NativePerfTuning.nativeSetGpuMaxClock(false)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed to release GPU max clock on exit", t)
                    }
                }
                if (wasPriority || wasBigCores) {
                    try {
                        NativePerfTuning.nativeApplySessionCpuTuning(
                            wasPriority,
                            0,
                            wasBigCores,
                            allCoreMask,
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed to revert CPU tuning on exit", t)
                    }
                }
            }
            executor.shutdown()
            executor.awaitTermination(400L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            executor.shutdownNow()
        }
    }

    private fun applySustainedOnUi(enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !sustainedPerformanceSupported) return
        activity.runOnUiThread {
            try {
                if (!activity.isDestroyed) {
                    activity.window?.setSustainedPerformanceMode(enabled)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "setSustainedPerformanceMode($enabled) failed", t)
            }
        }
    }

    private fun updateMaintenanceTimersLocked() {
        if (gpuMaxClockActive && gpuRefreshTask == null) {
            gpuRefreshTask =
                executor.scheduleAtFixedRate(
                    {
                        if (!stopped.get() && gpuMaxClockActive) {
                            try {
                                NativePerfTuning.nativeRefreshGpuMaxClock()
                            } catch (_: Throwable) {
                            }
                        }
                    },
                    GPU_REFRESH_INTERVAL_MS,
                    GPU_REFRESH_INTERVAL_MS,
                    TimeUnit.MILLISECONDS,
                )
        } else if (!gpuMaxClockActive && gpuRefreshTask != null) {
            gpuRefreshTask?.cancel(false)
            gpuRefreshTask = null
        }

        val wantCpuSweep = priorityBoostActive || preferBigCoresActive
        if (wantCpuSweep && cpuSweepTask == null) {
            cpuSweepTask =
                executor.scheduleAtFixedRate(
                    {
                        if (!stopped.get() && (priorityBoostActive || preferBigCoresActive)) {
                            try {
                                NativePerfTuning.nativeApplySessionCpuTuning(
                                    priorityBoostActive,
                                    TARGET_BOOST_NICE,
                                    preferBigCoresActive,
                                    bigCoreMask,
                                )
                            } catch (_: Throwable) {
                            }
                        }
                    },
                    CPU_SWEEP_INTERVAL_MS,
                    CPU_SWEEP_INTERVAL_MS,
                    TimeUnit.MILLISECONDS,
                )
        } else if (!wantCpuSweep && cpuSweepTask != null) {
            cpuSweepTask?.cancel(false)
            cpuSweepTask = null
        }
    }
}
