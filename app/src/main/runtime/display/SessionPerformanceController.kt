package com.winlator.cmod.runtime.display

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.winlator.cmod.runtime.system.NativePerfTuning
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class SessionPerformanceController(private val activity: Activity) {
    interface GpuCapHost {
        fun readSourceFrameCount(): Long
        fun readUserFpsLimit(): Int
        fun applyGuardFpsCap(fpsCap: Int)
    }

    companion object {
        private const val TAG = "SessionPerfController"
        private const val TARGET_BOOST_NICE = -8
        private const val GPU_REFRESH_INTERVAL_MS = 40L
        private const val CPU_SWEEP_INTERVAL_MS = 2000L
        private const val GPU_CAP_TICK_MS = 200L
        private const val MIN_GUARD_FPS = 18
        private const val IDLE_RELEASE_MS = 1500L

        private val NON_DESTRUCTIVE_GPU_LOAD_PATHS =
            arrayOf(
                "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
                "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
                "/sys/kernel/gpu/gpu_busy",
                "/sys/class/misc/mali0/device/utilisation",
            )
        private const val KGSL_GPUBUSY_PATH = "/sys/class/kgsl/kgsl-3d0/gpubusy"

        @Volatile private var cachedLoadPath: String? = null
        @Volatile private var cachedLoadPathChecked = false

        @JvmStatic
        fun readLiveGpuLoadPercent(): Int {
            val cached = cachedLoadPath
            if (cached != null) {
                val v = readGpuLoadFromPath(cached)
                if (v >= 0) return v
            }
            if (!cachedLoadPathChecked) {
                for (p in NON_DESTRUCTIVE_GPU_LOAD_PATHS) {
                    val v = readGpuLoadFromPath(p)
                    if (v >= 0) {
                        cachedLoadPath = p
                        cachedLoadPathChecked = true
                        return v
                    }
                }
                val v = readGpuLoadFromPath(KGSL_GPUBUSY_PATH)
                if (v >= 0) {
                    cachedLoadPath = KGSL_GPUBUSY_PATH
                    cachedLoadPathChecked = true
                    return v
                }
                cachedLoadPathChecked = true
            }
            return -1
        }

        private fun readGpuLoadFromPath(path: String): Int {
            val f = File(path)
            if (!f.exists() || !f.canRead()) return -1
            return try {
                BufferedReader(FileReader(f)).use { reader ->
                    val line = reader.readLine()?.trim() ?: return -1
                    if (path == KGSL_GPUBUSY_PATH) {
                        val parts = line.split(Regex("\\s+"))
                        if (parts.size >= 2) {
                            val busy = parts[0].toLongOrNull() ?: return -1
                            val total = parts[1].toLongOrNull() ?: return -1
                            if (total >= 5000L) ((100L * busy) / total).toInt().coerceIn(0, 100) else -1
                        } else {
                            -1
                        }
                    } else {
                        val digits = line.replace(Regex("[^0-9]"), "")
                        if (digits.isEmpty()) -1 else digits.toInt().coerceIn(0, 100)
                    }
                }
            } catch (_: Throwable) {
                -1
            }
        }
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
    @Volatile private var gpuLoadCapTargetPercent = 0
    @Volatile private var gpuCapHost: GpuCapHost? = null

    @Volatile var liveGpuLoadPercent: Int = -1
        private set

    @Volatile var activeGuardFpsCap: Int = 0
        private set

    private var gpuRefreshTask: ScheduledFuture<*>? = null
    private var cpuSweepTask: ScheduledFuture<*>? = null
    private var gpuCapTask: ScheduledFuture<*>? = null

    // Closed-loop GPU cap governor state (accessed only on executor thread)
    private var emaGpuLoad = -1f
    private var lastFrameCount = -1L
    private var lastFrameSampleNs = 0L
    private var lastFrameActiveNs = 0L
    private var measuredSourceFps = 0f
    private var belowTargetStreak = 0
    private var raiseDivider = 0

    fun setGpuCapHost(host: GpuCapHost?) {
        gpuCapHost = host
    }

    @JvmOverloads
    fun applyLive(
        sustainedMode: Boolean,
        threadPriorityBoost: Boolean,
        preferBigCores: Boolean,
        lockGpuMaxClock: Boolean,
        gpuLoadCapPercent: Int = 0,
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
        val prevGpuCap = gpuLoadCapTargetPercent

        priorityBoostActive = threadPriorityBoost
        preferBigCoresActive = preferBigCores
        gpuMaxClockActive = lockGpuMaxClock && adrenoGpuAvailable
        gpuLoadCapTargetPercent = if (gpuLoadCapPercent <= 0) 0 else gpuLoadCapPercent.coerceIn(60, 95)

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

                if (gpuLoadCapTargetPercent != prevGpuCap) {
                    resetGpuCapGovernorLocked()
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
        gpuLoadCapTargetPercent = 0
        activeGuardFpsCap = 0
        try {
            android.system.Os.setenv("WINNATIVE_XR_LOW_GPU_PRIORITY", "0", true)
        } catch (_: Throwable) {
        }
        try {
            gpuCapHost?.applyGuardFpsCap(0)
        } catch (_: Throwable) {
        }

        if (wasSustained) {
            applySustainedOnUi(false)
        }

        try {
            gpuRefreshTask?.cancel(false)
            gpuRefreshTask = null
            cpuSweepTask?.cancel(false)
            cpuSweepTask = null
            gpuCapTask?.cancel(false)
            gpuCapTask = null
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

    private fun resetGpuCapGovernorLocked() {
        emaGpuLoad = -1f
        lastFrameCount = -1L
        lastFrameSampleNs = 0L
        lastFrameActiveNs = 0L
        measuredSourceFps = 0f
        belowTargetStreak = 0
        raiseDivider = 0
        if (activeGuardFpsCap != 0) {
            activeGuardFpsCap = 0
            try {
                gpuCapHost?.applyGuardFpsCap(0)
            } catch (_: Throwable) {
            }
        }
    }

    private fun tickGpuLoadCapLocked() {
        val targetCap = gpuLoadCapTargetPercent
        val host = gpuCapHost
        if (targetCap <= 0 || host == null) {
            if (activeGuardFpsCap != 0) resetGpuCapGovernorLocked()
            return
        }

        val nowNs = System.nanoTime()
        val frames = host.readSourceFrameCount()
        if (lastFrameCount >= 0 && lastFrameSampleNs > 0L) {
            val dtNs = nowNs - lastFrameSampleNs
            val df = frames - lastFrameCount
            if (df > 0L && dtNs > 0L) {
                lastFrameActiveNs = nowNs
                val instFps = (df * 1_000_000_000.0 / dtNs).toFloat().coerceIn(1f, 240f)
                measuredSourceFps =
                    if (measuredSourceFps <= 0f) instFps else (measuredSourceFps * 0.65f + instFps * 0.35f)
            }
        } else if (frames > 0L) {
            lastFrameActiveNs = nowNs
        }
        lastFrameCount = frames
        lastFrameSampleNs = nowNs

        val rawLoad = readLiveGpuLoadPercent()
        if (rawLoad < 0) return
        liveGpuLoadPercent = rawLoad

        // If no game frames were presented recently (paused / idle desktop), release guard.
        if (lastFrameActiveNs == 0L || (nowNs - lastFrameActiveNs) > IDLE_RELEASE_MS * 1_000_000L) {
            if (activeGuardFpsCap != 0) {
                activeGuardFpsCap = 0
                host.applyGuardFpsCap(0)
            }
            emaGpuLoad = rawLoad.toFloat()
            belowTargetStreak = 0
            return
        }

        // Fast-attack / adaptive-release EMA: catch spikes immediately, track steep load drops
        // (e.g. exiting loading screens) quickly while staying smooth near the target ceiling.
        emaGpuLoad =
            if (emaGpuLoad < 0f) {
                rawLoad.toFloat()
            } else {
                val alpha =
                    when {
                        rawLoad > targetCap -> 0.55f
                        rawLoad <= targetCap - 12 -> 0.40f
                        else -> 0.30f
                    }
                emaGpuLoad * (1f - alpha) + rawLoad * alpha
            }

        val userLimit = host.readUserFpsLimit().coerceAtLeast(0)
        val ceiling = if (userLimit > 0) userLimit else 240
        val curCap = activeGuardFpsCap

        if (rawLoad > targetCap || emaGpuLoad > targetCap + 0.5f) {
            belowTargetStreak = 0
            raiseDivider = 0
            val newCap =
                if (curCap == 0) {
                    val baseFps =
                        when {
                            measuredSourceFps >= 15f -> measuredSourceFps
                            userLimit > 0 -> userLimit.toFloat()
                            else -> 60f
                        }
                    val denom = max(rawLoad.toFloat(), targetCap + 1f)
                    val proportional = (baseFps * (targetCap - 2f) / denom).roundToInt()
                    min(proportional, baseFps.roundToInt() - 1).coerceIn(MIN_GUARD_FPS, ceiling)
                } else {
                    val excess = max(rawLoad - targetCap, (emaGpuLoad - targetCap).roundToInt())
                    val step =
                        when {
                            excess >= 10 -> 3
                            excess >= 5 -> 2
                            else -> 1
                        }
                    max(MIN_GUARD_FPS, curCap - step)
                }
            if (newCap != curCap) {
                activeGuardFpsCap = newCap
                host.applyGuardFpsCap(newCap)
                Log.d(
                    TAG,
                    "GPU guard tighten: load=$rawLoad% ema=${emaGpuLoad.roundToInt()}% target=$targetCap% -> cap=${newCap}fps (src=${measuredSourceFps.roundToInt()})",
                )
            }
        } else if (curCap > 0 && emaGpuLoad < targetCap - 6f && rawLoad <= targetCap - 3) {
            belowTargetStreak++
            if (belowTargetStreak >= 2) {
                val headroom = targetCap - max(rawLoad.toFloat(), emaGpuLoad)
                val stepUp: Int
                val shouldTickRaise: Boolean
                when {
                    headroom >= 20f -> {
                        raiseDivider = 0
                        stepUp =
                            max(4, (curCap * headroom / (targetCap * 1.5f)).roundToInt())
                                .coerceIn(4, 10)
                        shouldTickRaise = true
                    }
                    headroom >= 12f -> {
                        raiseDivider = 0
                        stepUp = 3
                        shouldTickRaise = true
                    }
                    else -> {
                        raiseDivider++
                        shouldTickRaise = raiseDivider >= 2
                        if (shouldTickRaise) raiseDivider = 0
                        stepUp = 1
                    }
                }
                if (shouldTickRaise) {
                    val nextCap = curCap + stepUp
                    val shouldRelease =
                        (userLimit > 0 && nextCap >= userLimit) ||
                            (userLimit == 0 &&
                                ((belowTargetStreak >= 5 &&
                                    headroom >= 12f &&
                                    nextCap >= max(measuredSourceFps.roundToInt() + 6, 45)) ||
                                    (belowTargetStreak >= 10 &&
                                        nextCap >= max(measuredSourceFps.roundToInt() + 6, 75))))
                    if (shouldRelease) {
                        activeGuardFpsCap = 0
                        host.applyGuardFpsCap(0)
                        Log.d(
                            TAG,
                            "GPU guard release: load=$rawLoad% ema=${emaGpuLoad.roundToInt()}% target=$targetCap%",
                        )
                    } else {
                        val clamped = min(nextCap, ceiling)
                        if (clamped != curCap) {
                            activeGuardFpsCap = clamped
                            host.applyGuardFpsCap(clamped)
                        }
                    }
                }
            }
        } else {
            // Inside stable deadband [targetCap - 6, targetCap]: hold steady.
            belowTargetStreak = 0
            raiseDivider = 0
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

        val wantGpuCap = gpuLoadCapTargetPercent > 0
        if (wantGpuCap && gpuCapTask == null) {
            gpuCapTask =
                executor.scheduleAtFixedRate(
                    {
                        if (!stopped.get() && gpuLoadCapTargetPercent > 0) {
                            try {
                                tickGpuLoadCapLocked()
                            } catch (_: Throwable) {
                            }
                        }
                    },
                    GPU_CAP_TICK_MS,
                    GPU_CAP_TICK_MS,
                    TimeUnit.MILLISECONDS,
                )
        } else if (!wantGpuCap && gpuCapTask != null) {
            gpuCapTask?.cancel(false)
            gpuCapTask = null
            resetGpuCapGovernorLocked()
        }
    }
}
