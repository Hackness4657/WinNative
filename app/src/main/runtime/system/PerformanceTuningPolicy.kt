package com.winlator.cmod.runtime.system

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.winlator.cmod.runtime.container.Container
import com.winlator.cmod.runtime.container.Shortcut

object PerformanceTuningPolicy {
    const val PREF_SUSTAINED = "perf_global_sustained_mode"
    const val PREF_THREAD_PRIORITY = "perf_global_thread_priority_boost"
    const val PREF_PREFER_BIG_CORES = "perf_global_prefer_big_cores"
    const val PREF_LOCK_GPU_MAX = "perf_global_lock_gpu_max_clock"
    const val PREF_THERMAL_CONTROLLER = "perf_global_thermal_controller"
    const val PREF_GPU_LOAD_CAP = "perf_global_gpu_load_cap_percent"
    const val PREF_PANEL_OPACITY = "perf_panel_opacity_percent"

    const val EXTRA_SUSTAINED = "perfSustainedMode"
    const val EXTRA_THREAD_PRIORITY = "perfThreadPriorityBoost"
    const val EXTRA_PREFER_BIG_CORES = "perfPreferBigCores"
    const val EXTRA_LOCK_GPU_MAX = "perfLockGpuMaxClock"
    const val EXTRA_THERMAL_CONTROLLER = "perfThermalController"
    const val EXTRA_GPU_LOAD_CAP = "perfGpuLoadCapPercent"

    const val GPU_LOAD_CAP_OFF = 0
    const val GPU_LOAD_CAP_XR_DEFAULT = 80
    @JvmField val GPU_LOAD_CAP_OPTIONS = intArrayOf(0, 75, 80, 85, 90)

    const val PANEL_OPACITY_MIN = 35
    const val PANEL_OPACITY_MAX = 100
    const val PANEL_OPACITY_DEFAULT = 100

    data class GlobalDefaults(
        val sustainedMode: Boolean = false,
        val threadPriorityBoost: Boolean = false,
        val preferBigCores: Boolean = false,
        val lockGpuMaxClock: Boolean = false,
        val thermalController: Boolean = false,
        val gpuLoadCapPercent: Int = GPU_LOAD_CAP_OFF,
    )

    data class ToggleState(
        val enabled: Boolean,
        val usingGlobalDefault: Boolean,
    )

    data class IntState(
        val value: Int,
        val usingGlobalDefault: Boolean,
    )

    data class ResolvedState(
        val sustainedMode: ToggleState,
        val threadPriorityBoost: ToggleState,
        val preferBigCores: ToggleState,
        val lockGpuMaxClock: ToggleState,
        val thermalController: ToggleState,
        val gpuLoadCap: IntState,
        val panelOpacityPercent: Int,
    )

    @JvmStatic
    fun normalizeGpuLoadCap(raw: Int): Int {
        if (raw <= 0) return GPU_LOAD_CAP_OFF
        return raw.coerceIn(60, 95)
    }

    @JvmStatic
    fun isAndroidXrDevice(context: Context?): Boolean {
        if (context == null) return false
        return try {
            val pm = context.packageManager
            val features =
                arrayOf(
                    "android.software.xr.api.spatial",
                    "android.software.xr.api.openxr",
                    "android.hardware.xr.input",
                )
            if (features.any { pm.hasSystemFeature(it) }) return true
            if (Build.VERSION.SDK_INT >= 34 && pm.hasSystemFeature("android.software.xr.api.spatial")) {
                return true
            }
            val blob = (Build.MODEL + " " + Build.DEVICE + " " + Build.PRODUCT + " " + Build.MANUFACTURER)
                .lowercase()
            blob.contains("xreal") && (blob.contains("aura") || blob.contains("xr"))
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    @JvmOverloads
    fun defaultGpuLoadCapPercent(prefs: SharedPreferences?, context: Context? = null): Int {
        if (prefs != null && prefs.contains(PREF_GPU_LOAD_CAP)) {
            return normalizeGpuLoadCap(prefs.getInt(PREF_GPU_LOAD_CAP, GPU_LOAD_CAP_OFF))
        }
        return if (isAndroidXrDevice(context)) GPU_LOAD_CAP_XR_DEFAULT else GPU_LOAD_CAP_OFF
    }

    @JvmStatic
    @JvmOverloads
    fun loadGlobal(prefs: SharedPreferences?, context: Context? = null): GlobalDefaults {
        if (prefs == null) {
            return GlobalDefaults(gpuLoadCapPercent = defaultGpuLoadCapPercent(null, context))
        }
        return GlobalDefaults(
            sustainedMode = prefs.getBoolean(PREF_SUSTAINED, false),
            threadPriorityBoost = prefs.getBoolean(PREF_THREAD_PRIORITY, false),
            preferBigCores = prefs.getBoolean(PREF_PREFER_BIG_CORES, false),
            lockGpuMaxClock = prefs.getBoolean(PREF_LOCK_GPU_MAX, false),
            thermalController = prefs.getBoolean(PREF_THERMAL_CONTROLLER, false),
            gpuLoadCapPercent = defaultGpuLoadCapPercent(prefs, context),
        )
    }

    @JvmStatic
    fun saveGlobal(prefs: SharedPreferences?, defaults: GlobalDefaults) {
        prefs?.edit()
            ?.putBoolean(PREF_SUSTAINED, defaults.sustainedMode)
            ?.putBoolean(PREF_THREAD_PRIORITY, defaults.threadPriorityBoost)
            ?.putBoolean(PREF_PREFER_BIG_CORES, defaults.preferBigCores)
            ?.putBoolean(PREF_LOCK_GPU_MAX, defaults.lockGpuMaxClock)
            ?.putBoolean(PREF_THERMAL_CONTROLLER, defaults.thermalController)
            ?.putInt(PREF_GPU_LOAD_CAP, normalizeGpuLoadCap(defaults.gpuLoadCapPercent))
            ?.apply()
    }

    @JvmStatic
    fun loadPanelOpacity(prefs: SharedPreferences?): Int {
        val raw = prefs?.getInt(PREF_PANEL_OPACITY, PANEL_OPACITY_DEFAULT) ?: PANEL_OPACITY_DEFAULT
        return raw.coerceIn(PANEL_OPACITY_MIN, PANEL_OPACITY_MAX)
    }

    @JvmStatic
    fun savePanelOpacity(prefs: SharedPreferences?, percent: Int): Int {
        val clamped = percent.coerceIn(PANEL_OPACITY_MIN, PANEL_OPACITY_MAX)
        prefs?.edit()?.putInt(PREF_PANEL_OPACITY, clamped)?.apply()
        return clamped
    }

    private fun parseTriState(raw: String?): Boolean? =
        when (raw?.trim()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> null
        }

    private fun parseIntOrNull(raw: String?): Int? =
        raw?.trim()?.toIntOrNull()?.let { normalizeGpuLoadCap(it) }

    private fun resolveOne(
        globalValue: Boolean,
        shortcut: Shortcut?,
        container: Container?,
        extraKey: String,
    ): ToggleState {
        val scVal = parseTriState(shortcut?.getExtra(extraKey, null))
        if (scVal != null) {
            return ToggleState(enabled = scVal, usingGlobalDefault = false)
        }
        val cVal = parseTriState(container?.getExtra(extraKey, null))
        if (cVal != null) {
            return ToggleState(enabled = cVal, usingGlobalDefault = false)
        }
        return ToggleState(enabled = globalValue, usingGlobalDefault = true)
    }

    private fun resolveInt(
        globalValue: Int,
        shortcut: Shortcut?,
        container: Container?,
        extraKey: String,
    ): IntState {
        val scVal = parseIntOrNull(shortcut?.getExtra(extraKey, null))
        if (scVal != null) {
            return IntState(value = scVal, usingGlobalDefault = false)
        }
        val cVal = parseIntOrNull(container?.getExtra(extraKey, null))
        if (cVal != null) {
            return IntState(value = cVal, usingGlobalDefault = false)
        }
        return IntState(value = normalizeGpuLoadCap(globalValue), usingGlobalDefault = true)
    }

    @JvmStatic
    @JvmOverloads
    fun resolve(
        prefs: SharedPreferences?,
        shortcut: Shortcut?,
        container: Container?,
        context: Context? = null,
    ): ResolvedState {
        val g = loadGlobal(prefs, context)
        return ResolvedState(
            sustainedMode = resolveOne(g.sustainedMode, shortcut, container, EXTRA_SUSTAINED),
            threadPriorityBoost = resolveOne(g.threadPriorityBoost, shortcut, container, EXTRA_THREAD_PRIORITY),
            preferBigCores = resolveOne(g.preferBigCores, shortcut, container, EXTRA_PREFER_BIG_CORES),
            lockGpuMaxClock = resolveOne(g.lockGpuMaxClock, shortcut, container, EXTRA_LOCK_GPU_MAX),
            thermalController = resolveOne(g.thermalController, shortcut, container, EXTRA_THERMAL_CONTROLLER),
            gpuLoadCap = resolveInt(g.gpuLoadCapPercent, shortcut, container, EXTRA_GPU_LOAD_CAP),
            panelOpacityPercent = loadPanelOpacity(prefs),
        )
    }

    @JvmStatic
    fun setOverride(
        prefs: SharedPreferences?,
        shortcut: Shortcut?,
        container: Container?,
        extraKey: String,
        value: Boolean?,
    ) {
        val g = loadGlobal(prefs)
        val globalValue =
            when (extraKey) {
                EXTRA_SUSTAINED -> g.sustainedMode
                EXTRA_THREAD_PRIORITY -> g.threadPriorityBoost
                EXTRA_PREFER_BIG_CORES -> g.preferBigCores
                EXTRA_LOCK_GPU_MAX -> g.lockGpuMaxClock
                EXTRA_THERMAL_CONTROLLER -> g.thermalController
                else -> false
            }

        if (shortcut != null) {
            val containerVal = parseTriState(container?.getExtra(extraKey, null))
            val inherited = containerVal ?: globalValue
            if (value == null || value == inherited) {
                shortcut.putExtra(extraKey, null)
            } else {
                shortcut.putExtra(extraKey, if (value) "1" else "0")
            }
            shortcut.saveData()
        } else if (container != null) {
            if (value == null || value == globalValue) {
                container.putExtra(extraKey, null)
            } else {
                container.putExtra(extraKey, if (value) "1" else "0")
            }
            container.saveData()
        } else if (prefs != null && value != null) {
            val prefKey =
                when (extraKey) {
                    EXTRA_SUSTAINED -> PREF_SUSTAINED
                    EXTRA_THREAD_PRIORITY -> PREF_THREAD_PRIORITY
                    EXTRA_PREFER_BIG_CORES -> PREF_PREFER_BIG_CORES
                    EXTRA_LOCK_GPU_MAX -> PREF_LOCK_GPU_MAX
                    EXTRA_THERMAL_CONTROLLER -> PREF_THERMAL_CONTROLLER
                    else -> return
                }
            prefs.edit().putBoolean(prefKey, value).apply()
        }
    }

    @JvmStatic
    fun setIntOverride(
        prefs: SharedPreferences?,
        shortcut: Shortcut?,
        container: Container?,
        extraKey: String,
        value: Int?,
    ) {
        val g = loadGlobal(prefs)
        val globalValue =
            when (extraKey) {
                EXTRA_GPU_LOAD_CAP -> g.gpuLoadCapPercent
                else -> 0
            }
        val normalized = value?.let { normalizeGpuLoadCap(it) }

        if (shortcut != null) {
            val containerVal = parseIntOrNull(container?.getExtra(extraKey, null))
            val inherited = containerVal ?: globalValue
            if (normalized == null || normalized == inherited) {
                shortcut.putExtra(extraKey, null)
            } else {
                shortcut.putExtra(extraKey, normalized.toString())
            }
            shortcut.saveData()
        } else if (container != null) {
            if (normalized == null || normalized == globalValue) {
                container.putExtra(extraKey, null)
            } else {
                container.putExtra(extraKey, normalized.toString())
            }
            container.saveData()
        } else if (prefs != null && normalized != null) {
            if (extraKey == EXTRA_GPU_LOAD_CAP) {
                prefs.edit().putInt(PREF_GPU_LOAD_CAP, normalized).apply()
            }
        }
    }

    @JvmStatic
    fun resetOverrideToGlobal(
        shortcut: Shortcut?,
        container: Container?,
        extraKey: String,
    ) {
        if (shortcut != null) {
            shortcut.putExtra(extraKey, null)
            shortcut.saveData()
        }
        if (container != null) {
            container.putExtra(extraKey, null)
            container.saveData()
        }
    }

    @JvmStatic
    fun saveCurrentAsGlobal(
        prefs: SharedPreferences?,
        shortcut: Shortcut?,
        container: Container?,
        state: ResolvedState,
    ) {
        saveGlobal(
            prefs,
            GlobalDefaults(
                sustainedMode = state.sustainedMode.enabled,
                threadPriorityBoost = state.threadPriorityBoost.enabled,
                preferBigCores = state.preferBigCores.enabled,
                lockGpuMaxClock = state.lockGpuMaxClock.enabled,
                thermalController = state.thermalController.enabled,
                gpuLoadCapPercent = state.gpuLoadCap.value,
            ),
        )
        listOf(
            EXTRA_SUSTAINED,
            EXTRA_THREAD_PRIORITY,
            EXTRA_PREFER_BIG_CORES,
            EXTRA_LOCK_GPU_MAX,
            EXTRA_THERMAL_CONTROLLER,
            EXTRA_GPU_LOAD_CAP,
        ).forEach { key ->
            shortcut?.putExtra(key, null)
            container?.putExtra(key, null)
        }
        shortcut?.saveData()
        container?.saveData()
    }
}
