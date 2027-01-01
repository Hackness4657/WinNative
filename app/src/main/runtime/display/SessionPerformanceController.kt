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
        private const val THERMAL_TICK_MS = 1000L

        private val NON_DESTRUCTIVE_GPU_LOAD_PATHS =
            arrayOf(
                "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
                "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
                "/sys/kernel/gpu/gpu_busy",
                "/sys/class/misc/mali0/device/utilisation",
            )
        private const val KGSL_GPUBUSY_PATH = "/sys/class/kgsl/kgsl-3d0/gpubusy"
        private val GPU_MAX_CLOCK_PATHS =
            arrayOf(
                "/sys/class/kgsl/kgsl-3d0/max_clock_mhz",
                "/sys/class/kgsl/kgsl-3d0/devfreq/max_freq",
                "/sys/class/kgsl/kgsl-3d0/max_gpuclk",
            )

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

        @JvmStatic
        fun readGpuMaxClockMhz(): Int {
            for (path in GPU_MAX_CLOCK_PATHS) {
                val v = readClockMhzFromPath(path)
                if (v > 0) return v
            }
            return 0
        }

        private fun readClockMhzFromPath(path: String): Int {
            val f = File(path)
            if (!f.exists() || !f.canRead()) return 0
            return try {
                BufferedReader(FileReader(f)).use { reader ->
                    val line = reader.readLine()?.trim() ?: return 0
                    val digits = line.replace(Regex("[^0-9]"), "")
                    if (digits.isEmpty()) return 0
                    val raw = digits.toLongOrNull() ?: return 0
                    when {
                        raw > 100_000L -> (raw / 1_000_000L).toInt()
                        raw > 10_000L -> (raw / 1_000L).toInt()
                        else -> raw.toInt()
                    }
                }
            } catch (_: Throwable) {
                0
            }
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
    private val nopExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "GpuNopKeepalive").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }
    private val govExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "SessionPerfGov").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }

    @Volatile private var sustainedActive = false
    @Volatile private var priorityBoostActive = false
    @Volatile private var preferBigCoresActive = false
    @Volatile private var gpuMaxClockActive = false
    @Volatile private var gpuMaxClockWanted = false
    @Volatile private var thermalControllerEnabled = false
    @Volatile private var gpuLoadCapTargetPercent = 0
    @Volatile private var gpuCapHost: GpuCapHost? = null
    @Volatile private var paused = false
    @Volatile private var thermalFallbackActive = false

    @Volatile var liveGpuLoadPercent: Int = -1
        private set

    @Volatile var activeGuardFpsCap: Int = 0
        private set

    private var gpuRefreshTask: ScheduledFuture<*>? = null
    private var cpuSweepTask: ScheduledFuture<*>? = null
    private var gpuCapTask: ScheduledFuture<*>? = null
    private var thermalTask: ScheduledFuture<*>? = null

    private val gpuGovernor = GpuLoadCapGovernor()
    private val thermalHeadroom = ThermalHeadroomController()
    private val thermalFallback = ThermalStatusFallback()
    private var lastFrameCount = -1L
    private var lastFrameSampleNs = 0L
    private var lastFrameActiveNs = 0L
    private var measuredSourceFps = 0f
    private var lastThermalCeiling = 0
    private var lastThermalTimestampNs = 0L
    private var thermalListenerRegistered = false

    private val thermalListener =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            PowerManager.OnThermalStatusChangedListener { status ->
                try {
                    govExecutor.execute { onThermalStatusLocked(status) }
                } catch (_: Throwable) {
                }
            }
        } else {
            null
        }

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
        thermalController: Boolean = false,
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
        thermalControllerEnabled = thermalController
        SessionPerfOverlayState.thermalControllerEnabled = thermalController
        if (!thermalControllerEnabled) {
            thermalFallbackActive = false
            thermalFallback.reset()
            thermalHeadroom.reset()
            lastThermalCeiling = 0
            SessionPerfOverlayState.winNativeThrottling = false
        }
        gpuMaxClockWanted = lockGpuMaxClock && adrenoGpuAvailable
        gpuMaxClockActive = gpuMaxClockWanted && !paused && !thermalFallbackActive
        SessionPerfOverlayState.gpuClockLockHeld = gpuMaxClockActive
        gpuLoadCapTargetPercent = if (gpuLoadCapPercent <= 0) 0 else gpuLoadCapPercent.coerceIn(60, 95)

        ensureThermalMonitoring()

        try {
            nopExecutor.execute {
                if (stopped.get()) return@execute
                if (gpuMaxClockActive != prevGpuLock) {
                    try {
                        NativePerfTuning.nativeSetGpuMaxClock(gpuMaxClockActive)
                    } catch (t: Throwable) {
                        Log.w(TAG, "nativeSetGpuMaxClock($gpuMaxClockActive) failed", t)
                    }
                }
                updateNopTimerLocked()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to schedule GPU keepalive apply", t)
        }

        try {
            govExecutor.execute {
                if (stopped.get()) return@execute

                val needPriorityChange = priorityBoostActive || prevPriority
                val needAffinityChange = preferBigCoresActive || prevBigCores
                if ((needPriorityChange || needAffinityChange) && !thermalFallbackActive) {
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

                if (!thermalControllerEnabled) {
                    applyEffectiveRealFrameCapLocked()
                    publishPacerInputsLocked(System.nanoTime())
                }

                updateGovernorTimersLocked()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to schedule live performance apply", t)
        }
    }

    fun onHostPause() {
        if (stopped.get()) return
        paused = true
        releaseGpuLockForPauseOrThermal("pause")
    }

    fun onHostResume() {
        if (stopped.get()) return
        paused = false
        if (thermalFallbackActive) return
        restoreGpuLockIfWanted("resume")
    }

    fun readLiveGpuClockMhz(): Int =
        try {
            com.winlator.cmod.runtime.system.KgslGpuClockReader.readGpuClockMhz().coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }

    fun stopAndRevert() {
        if (!stopped.compareAndSet(false, true)) return

        unregisterThermalMonitoring()

        try {
            com.winlator.cmod.runtime.system.KgslGpuClockReader.release()
        } catch (_: Throwable) {
        }

        val wasSustained = sustainedActive
        val wasPriority = priorityBoostActive
        val wasBigCores = preferBigCoresActive
        val wasGpuLock = gpuMaxClockActive || gpuMaxClockWanted

        sustainedActive = false
        priorityBoostActive = false
        preferBigCoresActive = false
        gpuMaxClockActive = false
        gpuMaxClockWanted = false
        thermalControllerEnabled = false
        gpuLoadCapTargetPercent = 0
        SessionPerfOverlayState.thermalControllerEnabled = false
        SessionPerfOverlayState.winNativeThrottling = false
        SessionPerfOverlayState.gpuClockLockHeld = false
        activeGuardFpsCap = 0
        try {
            android.system.Os.setenv("WINNATIVE_XR_LOW_GPU_PRIORITY", "0", true)
        } catch (_: Throwable) {
        }
        try {
            gpuCapHost?.applyGuardFpsCap(0)
        } catch (_: Throwable) {
        }
        PacerInputs.publish(0, System.nanoTime(), 0, System.nanoTime())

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
            thermalTask?.cancel(false)
            thermalTask = null
        } catch (_: Throwable) {
        }

        try {
            nopExecutor.execute {
                if (wasGpuLock) {
                    try {
                        NativePerfTuning.nativeSetGpuMaxClock(false)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed to release GPU max clock on exit", t)
                    }
                }
            }
            govExecutor.execute {
                if (wasPriority || wasBigCores) {
                    try {
                        NativePerfTuning.nativeRevertSessionCpuTuning()
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed to revert CPU tuning on exit", t)
                    }
                }
            }
            nopExecutor.shutdown()
            govExecutor.shutdown()
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                nopExecutor.awaitTermination(400L, TimeUnit.MILLISECONDS)
                govExecutor.awaitTermination(400L, TimeUnit.MILLISECONDS)
            }
        } catch (_: Throwable) {
            nopExecutor.shutdownNow()
            govExecutor.shutdownNow()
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
        gpuGovernor.reset()
        lastFrameCount = -1L
        lastFrameSampleNs = 0L
        lastFrameActiveNs = 0L
        measuredSourceFps = 0f
        if (activeGuardFpsCap != 0) {
            activeGuardFpsCap = 0
            try {
                gpuCapHost?.applyGuardFpsCap(0)
            } catch (_: Throwable) {
            }
        }
        publishPacerInputsLocked(System.nanoTime())
    }

    private fun tickGpuLoadCapLocked() {
        val targetCap = gpuLoadCapTargetPercent
        val host = gpuCapHost
        if (targetCap <= 0 || host == null) {
            if (activeGuardFpsCap != 0) resetGpuCapGovernorLocked()
            return
        }

        val nowNs = System.nanoTime()
        val nowMs = nowNs / 1_000_000L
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

        val rawBusy = readLiveGpuLoadPercent()
        if (rawBusy < 0) return
        val curMhz = readLiveGpuClockMhz()
        val maxMhz = readGpuMaxClockMhz()
        val load = GpuLoadCapGovernor.normalizedLoad(rawBusy, curMhz, maxMhz)
        liveGpuLoadPercent = load.roundToInt()

        val lastActiveMs = if (lastFrameActiveNs == 0L) 0L else lastFrameActiveNs / 1_000_000L
        val framesActive = lastFrameActiveNs != 0L
        val decision =
            gpuGovernor.tick(
                nowMs = nowMs,
                nowNs = nowNs,
                loadPercent = load,
                targetCap = targetCap,
                sourceFps = measuredSourceFps,
                userFpsLimit = host.readUserFpsLimit().coerceAtLeast(0),
                framesActive = framesActive,
                lastFrameActiveMs = lastActiveMs,
            )
        if (decision.changed || decision.capFps != activeGuardFpsCap) {
            activeGuardFpsCap = decision.capFps
            try {
                host.applyGuardFpsCap(decision.capFps)
            } catch (_: Throwable) {
            }
            Log.d(
                TAG,
                "GPU guard: load=${load.roundToInt()}% avg=${decision.averageLoad.roundToInt()}% " +
                    "target=$targetCap% -> cap=${decision.capFps}fps (src=${measuredSourceFps.roundToInt()})",
            )
        }
        publishPacerInputsLocked(nowNs)
    }

    private fun tickThermalHeadroomLocked() {
        if (!thermalControllerEnabled) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val headroom =
            try {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.getThermalHeadroom(10) ?: Float.NaN
            } catch (_: Throwable) {
                Float.NaN
            }
        val nowNs = System.nanoTime()
        val nowMs = nowNs / 1_000_000L
        val status =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    pm?.currentThermalStatus ?: 0
                } catch (_: Throwable) {
                    0
                }
            } else {
                0
            }
        val ceiling =
            ThermalPerfPolicy.fpsCeilingForStatus(
                thermalControllerEnabled,
                status,
                thermalHeadroom.tick(nowMs, headroom, status, thermalControllerEnabled),
            )
        if (ceiling != lastThermalCeiling) {
            lastThermalCeiling = ceiling
            lastThermalTimestampNs = nowNs
            applyEffectiveRealFrameCapLocked()
            publishPacerInputsLocked(nowNs)
            SessionPerfOverlayState.winNativeThrottling = thermalControllerEnabled && ceiling > 0
            Log.d(TAG, "Thermal status=$status headroom=$headroom ceiling=${ceiling}fps level=${thermalHeadroom.level}")
        } else {
            SessionPerfOverlayState.winNativeThrottling =
                thermalControllerEnabled && (thermalFallbackActive || lastThermalCeiling > 0)
        }
    }

    private fun onThermalStatusLocked(status: Int) {
        if (stopped.get()) return
        if (!thermalControllerEnabled) {
            if (thermalFallbackActive) {
                thermalFallbackActive = false
                SessionPerfOverlayState.winNativeThrottling = false
                if (!paused) restoreGpuLockIfWanted("thermal-controller-off")
            }
            return
        }
        val nowMs = System.nanoTime() / 1_000_000L
        val engaged = thermalFallback.onStatus(nowMs, status, thermalControllerEnabled)
        if (engaged && !thermalFallbackActive) {
            thermalFallbackActive = true
            SessionPerfOverlayState.winNativeThrottling = true
            SessionPerfOverlayState.gpuClockLockHeld = false
            Log.w(TAG, "Thermal status $status: releasing GPU lock, keepalive, and CPU sweep")
            releaseGpuLockForPauseOrThermal("thermal")
            try {
                govExecutor.execute {
                    cpuSweepTask?.cancel(false)
                    cpuSweepTask = null
                    try {
                        NativePerfTuning.nativeRevertSessionCpuTuning()
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed to restore nice values on thermal fallback", t)
                    }
                }
            } catch (_: Throwable) {
            }
        } else if (!engaged && thermalFallbackActive) {
            thermalFallbackActive = false
            SessionPerfOverlayState.winNativeThrottling = lastThermalCeiling > 0
            Log.i(TAG, "Thermal status recovered; restoring session performance controls")
            if (!paused) restoreGpuLockIfWanted("thermal-recover")
            try {
                govExecutor.execute {
                    if (priorityBoostActive || preferBigCoresActive) {
                        try {
                            NativePerfTuning.nativeApplySessionCpuTuning(
                                priorityBoostActive,
                                if (priorityBoostActive) TARGET_BOOST_NICE else 0,
                                preferBigCoresActive,
                                if (preferBigCoresActive) bigCoreMask else allCoreMask,
                            )
                        } catch (_: Throwable) {
                        }
                    }
                    updateGovernorTimersLocked()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyEffectiveRealFrameCapLocked() {
        val host = gpuCapHost ?: return
        val gpuCap = activeGuardFpsCap
        val thermalCap = lastThermalCeiling
        val effective =
            when {
                gpuCap > 0 && thermalCap > 0 -> minOf(gpuCap, thermalCap)
                gpuCap > 0 -> gpuCap
                thermalCap > 0 -> thermalCap
                else -> 0
            }
        try {
            host.applyGuardFpsCap(effective)
        } catch (_: Throwable) {
        }
    }

    private fun publishPacerInputsLocked(nowNs: Long) {
        val thermalCeiling = if (thermalControllerEnabled) lastThermalCeiling else 0
        PacerInputs.publish(
            activeGuardFpsCap,
            gpuGovernor.lastGuardTimestampNs,
            thermalCeiling,
            lastThermalTimestampNs,
        )
    }

    private fun releaseGpuLockForPauseOrThermal(reason: String) {
        gpuMaxClockActive = false
        SessionPerfOverlayState.gpuClockLockHeld = false
        try {
            nopExecutor.execute {
                gpuRefreshTask?.cancel(false)
                gpuRefreshTask = null
                try {
                    NativePerfTuning.nativeSetGpuMaxClock(false)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to release GPU max clock on $reason", t)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun restoreGpuLockIfWanted(reason: String) {
        if (!gpuMaxClockWanted || paused || thermalFallbackActive) return
        gpuMaxClockActive = true
        SessionPerfOverlayState.gpuClockLockHeld = true
        try {
            nopExecutor.execute {
                try {
                    NativePerfTuning.nativeSetGpuMaxClock(true)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to restore GPU max clock on $reason", t)
                }
                updateNopTimerLocked()
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateNopTimerLocked() {
        if (gpuMaxClockActive && gpuRefreshTask == null) {
            gpuRefreshTask =
                nopExecutor.scheduleAtFixedRate(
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
    }

    private fun updateGovernorTimersLocked() {
        val wantCpuSweep = (priorityBoostActive || preferBigCoresActive) && !thermalFallbackActive
        if (wantCpuSweep && cpuSweepTask == null) {
            cpuSweepTask =
                govExecutor.scheduleAtFixedRate(
                    {
                        if (!stopped.get() && !thermalFallbackActive &&
                            (priorityBoostActive || preferBigCoresActive)
                        ) {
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
                govExecutor.scheduleAtFixedRate(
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

        if (!thermalControllerEnabled && thermalTask != null) {
            thermalTask?.cancel(false)
            thermalTask = null
            lastThermalCeiling = 0
            applyEffectiveRealFrameCapLocked()
            publishPacerInputsLocked(System.nanoTime())
        } else if (thermalControllerEnabled && thermalTask == null) {
            thermalTask =
                govExecutor.scheduleAtFixedRate(
                    {
                        if (!stopped.get()) {
                            try {
                                tickThermalHeadroomLocked()
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                                    if (pm != null) onThermalStatusLocked(pm.currentThermalStatus)
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    },
                    THERMAL_TICK_MS,
                    THERMAL_TICK_MS,
                    TimeUnit.MILLISECONDS,
                )
        }
    }

    private fun ensureThermalMonitoring() {
        if (thermalListenerRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListener != null) {
            try {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.addThermalStatusListener(thermalListener)
                thermalListenerRegistered = true
            } catch (t: Throwable) {
                Log.w(TAG, "addThermalStatusListener failed", t)
            }
        }
        try {
            govExecutor.execute { updateGovernorTimersLocked() }
        } catch (_: Throwable) {
        }
    }

    private fun unregisterThermalMonitoring() {
        if (!thermalListenerRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListener != null) {
            try {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.removeThermalStatusListener(thermalListener)
            } catch (_: Throwable) {
            }
        }
        thermalListenerRegistered = false
    }
}
