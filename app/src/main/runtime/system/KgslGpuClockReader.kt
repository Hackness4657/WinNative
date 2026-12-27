package com.winlator.cmod.runtime.system

import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Shared no-root GPU clock reader (MHz) for both MangoHUD and the Performance drawer panel.
 *
 * 1. Tries readable sysfs nodes first (zero GPU job overhead when sysfs is accessible).
 * 2. When KGSL sysfs nodes are SELinux-blocked (e.g. XREAL Aura and modern Android Adreno
 *    devices), falls back to the no-root /dev/kgsl-3d0 hardware cycle-counter sampler
 *    (ported from DroidDeck / Bannerlator).
 * 3. Sampling runs asynchronously on a dedicated daemon worker at most every 500ms, auto-closes
 *    5s after the last request, and also closes immediately on [release] when a container exits.
 */
object KgslGpuClockReader {
    private const val TAG = "KgslGpuClockReader"
    private const val KGSL_DEV = "/dev/kgsl-3d0"
    private const val SAMPLE_PERIOD_MS = 500L
    private const val STALE_MS = 3_000L
    private const val IDLE_CLOSE_MS = 5_000L
    private const val RETRY_BACKOFF_MS = 30_000L

    private val STATIC_SYSFS_PATHS =
        listOf(
            "/sys/class/kgsl/kgsl-3d0/gpuclk",
            "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq",
            "/sys/class/kgsl/kgsl-3d0/gpu_clock",
            "/sys/class/kgsl/kgsl-3d0/clock_mhz",
            "/sys/kernel/gpu/gpu_clock",
            "/sys/devices/platform/gpusysfs/gpu_clock",
            "/sys/class/misc/mali0/device/clock",
            "/sys/class/devfreq/kgsl-3d0/cur_freq",
            "/sys/class/devfreq/3d00000.qcom,kgsl-3d0/cur_freq",
            "/sys/class/devfreq/2c00000.qcom,kgsl-3d0/cur_freq",
            "/sys/class/devfreq/5000000.qcom,kgsl-3d0/cur_freq",
            "/sys/class/devfreq/5900000.qcom,kgsl-3d0/cur_freq",
            "/sys/class/devfreq/gpu/cur_freq",
        )

    private val nativeLock = Any()

    private var sysfsSearched = false
    private var sysfsPath: String? = null

    private var nativeHandle = 0L
    private var retryAtMs = 0L
    private var samplePending = false
    private var lastAskedMs = 0L
    private var lastGoodMs = 0L
    private var lastMhz = -1
    private var lastTouchMs = 0L

    private var worker: ScheduledExecutorService? = null
    private var idleFuture: ScheduledFuture<*>? = null

    /**
     * Returns current GPU clock in MHz (> 0), or -1 if unavailable / still warming up.
     * Never blocks the caller on GPU command submission.
     */
    @JvmStatic
    fun readGpuClockMhz(): Int {
        val sysfsMhz = readFromSysfs()
        if (sysfsMhz > 0) return sysfsMhz
        return readFromKgslCycleCounter()
    }

    /**
     * Explicitly closes the native KGSL cycle-counter sampler (called on container exit).
     */
    @JvmStatic
    fun release() {
        synchronized(nativeLock) {
            val handleToClose: Long
            synchronized(this) {
                idleFuture?.cancel(false)
                idleFuture = null
                samplePending = false
                lastMhz = -1
                lastGoodMs = 0L
                lastAskedMs = 0L
                handleToClose = nativeHandle
                nativeHandle = 0L
            }
            if (handleToClose != 0L) {
                try {
                    NativePerfTuning.nativeCloseGpuClockSampler(handleToClose)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to close KGSL clock sampler on release", t)
                }
            }
        }
    }

    private fun readFromSysfs(): Int {
        val path = synchronized(this) {
            if (!sysfsSearched) {
                sysfsSearched = true
                sysfsPath = discoverReadableSysfsPath()
            }
            sysfsPath
        } ?: return -1

        val raw = readLongFile(File(path))
        if (raw <= 0L) return -1
        return normalizeMhz(raw)
    }

    private fun discoverReadableSysfsPath(): String? {
        for (p in STATIC_SYSFS_PATHS) {
            if (readLongFile(File(p)) > 0L) return p
        }
        val devfreqRoots = arrayOf(File("/sys/class/devfreq"), File("/sys/devices/virtual/devfreq"))
        for (root in devfreqRoots) {
            val nodes = root.listFiles() ?: continue
            for (node in nodes) {
                val name = node.name.lowercase(Locale.US)
                if (name.contains("kgsl") || name.contains("gpu") || name.contains("mali")) {
                    val cur = File(node, "cur_freq")
                    if (readLongFile(cur) > 0L) return cur.absolutePath
                }
            }
        }
        return null
    }

    private fun readLongFile(file: File): Long {
        if (!file.canRead()) return -1L
        return try {
            val line = file.bufferedReader().use { it.readLine() }?.trim() ?: return -1L
            if (line.isEmpty()) return -1L
            val token = line.split(Regex("\\s+")).firstOrNull() ?: return -1L
            token.toLongOrNull() ?: -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun normalizeMhz(raw: Long): Int {
        val mhz =
            when {
                raw >= 1_000_000L -> raw / 1_000_000L // Hz -> MHz
                raw >= 10_000L -> raw / 1_000L        // kHz -> MHz
                else -> raw                           // already MHz
            }
        return if (mhz in 1..3000) mhz.toInt() else -1
    }

    @Synchronized
    private fun readFromKgslCycleCounter(): Int {
        if (!File(KGSL_DEV).exists()) return -1
        val now = SystemClock.elapsedRealtime()
        touchLocked(now)

        if (nativeHandle == 0L && now < retryAtMs) {
            return -1
        }
        if (!samplePending && (lastAskedMs == 0L || now - lastAskedMs >= SAMPLE_PERIOD_MS)) {
            samplePending = true
            lastAskedMs = now
            ensureWorkerLocked().execute(::runSampleOnWorker)
        }
        if (lastMhz > 0 && now - lastGoodMs > STALE_MS) {
            lastMhz = -1
        }
        return lastMhz
    }

    private fun runSampleOnWorker() {
        synchronized(nativeLock) {
            var handle = synchronized(this) { nativeHandle }
            if (handle == 0L) {
                handle = openSamplerLocked()
                if (handle == 0L) {
                    synchronized(this) { samplePending = false }
                    return
                }
            }

            // Re-verify handle is still active inside nativeLock before touching native memory.
            val active = synchronized(this) { nativeHandle == handle }
            if (!active) {
                synchronized(this) { samplePending = false }
                return
            }

            val sampled =
                try {
                    NativePerfTuning.nativeSampleGpuClockMhz(handle)
                } catch (t: Throwable) {
                    Log.w(TAG, "nativeSampleGpuClockMhz failed", t)
                    -1
                }

            synchronized(this) {
                if (nativeHandle == handle && sampled > 0) {
                    lastMhz = sampled
                    lastGoodMs = SystemClock.elapsedRealtime()
                }
                samplePending = false
            }
        }
    }

    private fun openSamplerLocked(): Long {
        val err = IntArray(1)
        val handle =
            try {
                NativePerfTuning.nativeOpenGpuClockSampler(err)
            } catch (t: Throwable) {
                Log.w(TAG, "nativeOpenGpuClockSampler threw", t)
                0L
            }
        if (handle == 0L) {
            Log.i(TAG, "KGSL cycle-counter sampler unavailable (err=${err[0]}), will retry later")
            synchronized(this) {
                retryAtMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
            }
            return 0L
        }

        // Verify up to 3 initial samples so a single preempted IB does not falsely reject the device.
        var firstMhz = -1
        var lastCode = 0
        for (attempt in 0 until 3) {
            lastCode =
                try {
                    NativePerfTuning.nativeSampleGpuClockMhz(handle)
                } catch (_: Throwable) {
                    -1
                }
            if (lastCode > 0) {
                firstMhz = lastCode
                break
            }
        }

        if (firstMhz <= 0) {
            Log.i(TAG, "KGSL cycle-counter gave no usable initial reading (code=$lastCode)")
            try {
                NativePerfTuning.nativeCloseGpuClockSampler(handle)
            } catch (_: Throwable) {
            }
            synchronized(this) {
                retryAtMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
            }
            return 0L
        }

        val keepOpen: Boolean
        synchronized(this) {
            // If release() was called while we were opening, close immediately instead of leaking.
            if (idleFuture == null) {
                keepOpen = false
            } else {
                nativeHandle = handle
                lastMhz = firstMhz
                lastGoodMs = SystemClock.elapsedRealtime()
                keepOpen = true
            }
        }
        if (!keepOpen) {
            try {
                NativePerfTuning.nativeCloseGpuClockSampler(handle)
            } catch (_: Throwable) {
            }
            return 0L
        }
        Log.i(TAG, "No-root KGSL GPU cycle-counter clock active ($firstMhz MHz)")
        return handle
    }

    private fun touchLocked(now: Long) {
        lastTouchMs = now
        if (idleFuture == null) {
            idleFuture =
                ensureWorkerLocked().scheduleWithFixedDelay(
                    ::closeIfIdle,
                    1L,
                    1L,
                    TimeUnit.SECONDS,
                )
        }
    }

    private fun ensureWorkerLocked(): ScheduledExecutorService =
        worker ?: Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "hud-kgsl-clock").apply { isDaemon = true }
        }.also { worker = it }

    private fun closeIfIdle() {
        synchronized(nativeLock) {
            val handleToClose: Long
            synchronized(this) {
                if (SystemClock.elapsedRealtime() - lastTouchMs < IDLE_CLOSE_MS) return
                handleToClose = nativeHandle
                nativeHandle = 0L
                lastMhz = -1
                lastGoodMs = 0L
                samplePending = false
                idleFuture?.cancel(false)
                idleFuture = null
            }
            if (handleToClose != 0L) {
                try {
                    NativePerfTuning.nativeCloseGpuClockSampler(handleToClose)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
