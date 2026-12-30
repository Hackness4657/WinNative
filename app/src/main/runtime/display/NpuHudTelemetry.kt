package com.winlator.cmod.runtime.display

import java.io.File
import kotlin.math.roundToInt

/**
 * NPU HUD readings.
 *
 * Usage is this app's own frame-generation duty cycle over a 1200 ms window,
 * labeled "app". It is not a system-wide NPU counter.
 *
 * Frequency is shown only when a sysfs node was opened and returned a clock.
 * No SoC table and no duty-scaled estimate. The CDSP L3 latency-vote node is
 * labeled "CDSP L3", never "NPU".
 */
object NpuHudTelemetry {
    const val WINDOW_MS = 1200L
    private const val MAX_SAMPLES = 96

    data class ClockReading(
        val mhz: Int?,
        val label: String,
        val reason: String,
        val sourcePath: String?,
    ) {
        val available: Boolean
            get() = mhz != null && mhz > 0 && !sourcePath.isNullOrEmpty()
    }

    data class ProbeLine(
        val path: String,
        val exists: Boolean,
        val readable: Boolean,
        val value: String,
    )

    private data class Span(val endMs: Long, val durationMs: Float)

    private val lock = Any()
    private val spans = ArrayDeque<Span>(MAX_SAMPLES)
    @Volatile private var pathActive = false
    @Volatile private var lastProbeLog = ""

    private val fixedClockNodes =
        listOf(
            "/sys/kernel/npu/npu_clock",
            "/sys/class/npu/npu0/freq",
            "/sys/class/devfreq/soc:qcom,npu/cur_freq",
            "/sys/class/devfreq/aa00000.qcom,npu/cur_freq",
            "/sys/class/devfreq/soc:qcom,cdsp-cdsp-l3-lat/cur_freq",
            "/sys/class/kgsl/kgsl-3d0/npu_clock",
        )

    private val loadNodes =
        listOf(
            "/sys/class/devfreq/soc:qcom,npu/load",
            "/sys/class/devfreq/soc:qcom,cdsp/load",
        )

    @JvmStatic
    fun setPathActive(active: Boolean) {
        pathActive = active
        if (!active) {
            synchronized(lock) { spans.clear() }
        }
    }

    @JvmStatic
    fun recordNpuSpanMs(durationMs: Float) {
        if (durationMs <= 0f) return
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(lock) {
            pruneLocked(now)
            if (spans.size >= MAX_SAMPLES) spans.removeFirst()
            spans.addLast(Span(now, durationMs))
        }
    }

    /** Null when the NPU path has produced no samples. Never a fabricated idle 0. */
    @JvmStatic
    @JvmOverloads
    fun appUsagePercent(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Int? {
        if (!pathActive) return null
        var active = 0f
        var samples = 0
        synchronized(lock) {
            pruneLocked(nowMs)
            samples = spans.size
            for (span in spans) {
                val start = span.endMs - span.durationMs
                val clipped = start.coerceAtLeast((nowMs - WINDOW_MS).toFloat())
                active += (span.endMs - clipped).coerceAtLeast(0f)
            }
        }
        if (samples == 0) return null
        return ((active / WINDOW_MS.toFloat()) * 100f).roundToInt().coerceIn(0, 99)
    }

    @JvmStatic
    fun formatLoad(usage: Int?): String = formatLoadCell(pathActive, usage)

    @JvmStatic
    fun formatLoadCell(pathActive: Boolean, usage: Int?): String =
        when {
            !pathActive -> "n/a (off)"
            usage == null -> "n/a (no sample)"
            else -> "$usage% app"
        }

    @JvmStatic
    fun formatNpuMs(active: Boolean, ms: Float): String =
        when {
            !active -> "n/a (inactive)"
            ms <= 0f -> "n/a (no sample)"
            else -> String.format(java.util.Locale.US, "%.1f ms", ms)
        }

    @JvmStatic
    fun formatGpuMs(enabled: Boolean, measured: Boolean, ms: Float): String =
        when {
            !enabled -> "n/a (off)"
            !measured || ms <= 0f -> "n/a (unmeasured)"
            else -> String.format(java.util.Locale.US, "%.1f ms", ms)
        }

    @JvmStatic
    fun formatDiag(
        status: String,
        npuActive: Boolean,
        npuMs: Float,
        npuEnabled: Boolean,
        gpuMeasured: Boolean,
        gpuMs: Float,
    ): String =
        "npu fg: $status  npu ${formatNpuMs(npuActive, npuMs)}  gpu ${formatGpuMs(npuEnabled, gpuMeasured, gpuMs)}"

    @JvmStatic
    fun formatClock(reading: ClockReading): String {
        if (!reading.available) return "n/a"
        return reading.mhz.toString()
    }

    @JvmStatic
    fun clockUnit(reading: ClockReading): String =
        if (!reading.available) reading.reason else if (reading.label == "CDSP L3") "MHz L3" else "MHz"

    @JvmStatic
    @JvmOverloads
    fun probeClock(reader: SysfsReader = FileSysfsReader): ClockReading {
        val lines = probeAll(reader)
        lastProbeLog = lines.joinToString(" | ") { line ->
            val state =
                when {
                    line.readable -> "readable=${line.value}"
                    line.exists -> "unreadable"
                    else -> "absent"
                }
            "${line.path}:$state"
        }

        var l3: ClockReading? = null
        for (line in lines) {
            if (!line.readable) continue
            val mhz = parseMhz(line.value) ?: continue
            val reading =
                ClockReading(
                    mhz = mhz,
                    label = if (isCdspL3(line.path)) "CDSP L3" else "NPU",
                    reason = "",
                    sourcePath = line.path,
                )
            if (reading.label == "NPU") return reading
            if (l3 == null) l3 = reading
        }
        if (l3 != null) return l3
        val anyExists = lines.any { it.exists }
        return ClockReading(
            mhz = null,
            label = "NPU",
            reason = if (anyExists) "unreadable" else "absent",
            sourcePath = null,
        )
    }

    @JvmStatic
    fun lastProbeReport(): String = lastProbeLog

    fun probeAll(reader: SysfsReader = FileSysfsReader): List<ProbeLine> {
        val paths = LinkedHashSet<String>()
        paths.addAll(fixedClockNodes)
        paths.addAll(loadNodes)
        for (name in reader.listDevfreq()) {
            val lower = name.lowercase()
            if (lower.contains("npu") || lower.contains("cdsp") || lower.contains("hexagon") || lower.contains("nsp")) {
                paths.add("/sys/class/devfreq/$name/cur_freq")
                paths.add("/sys/class/devfreq/$name/load")
            }
        }
        return paths.map { path ->
            val exists = reader.exists(path)
            val value = if (exists) reader.read(path) else null
            ProbeLine(path, exists, value != null, value ?: "")
        }
    }

    fun parseMhz(raw: String): Int? {
        val digits = raw.trim().substringBefore(' ').toLongOrNull() ?: return null
        if (digits <= 0L) return null
        val mhz =
            when {
                digits > 10_000_000L -> (digits / 1_000_000L).toInt()
                digits > 10_000L -> (digits / 1_000L).toInt()
                else -> digits.toInt()
            }
        return mhz.takeIf { it in 50..4000 }
    }

    fun isCdspL3(path: String): Boolean = path.contains("cdsp-cdsp-l3-lat")

    private fun pruneLocked(nowMs: Long) {
        val cutoff = nowMs - WINDOW_MS
        while (spans.isNotEmpty() && spans.first().endMs < cutoff) spans.removeFirst()
    }

    interface SysfsReader {
        fun exists(path: String): Boolean
        fun read(path: String): String?
        fun listDevfreq(): List<String>
    }

    object FileSysfsReader : SysfsReader {
        override fun exists(path: String): Boolean = File(path).exists()

        override fun read(path: String): String? =
            try {
                val file = File(path)
                if (!file.canRead()) null else file.readText().lineSequence().firstOrNull()?.trim()
            } catch (_: Throwable) {
                null
            }

        override fun listDevfreq(): List<String> =
            try {
                File("/sys/class/devfreq").list()?.toList() ?: emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
    }
}
