package com.winlator.cmod.feature.settings

import android.content.Context
import com.winlator.cmod.R
import com.winlator.cmod.runtime.input.controls.ControllerVisibilityPolicy
import com.winlator.cmod.runtime.input.controls.ExternalController

data class ControllerVisibilityOptionList(
    val modeValues: List<String>,
    val displayLabels: List<String>,
    val rawLabels: List<String>,
    val selectedIndex: Int,
)

object ControllerVisibilityUiHelper {
    enum class Scope {
        GLOBAL,
        CONTAINER,
        GAME,
    }

    fun buildOptions(
        context: Context,
        scope: Scope,
        currentMode: String?,
        currentLabel: String?,
        extraSdlControllers: List<ExternalController>? = null,
    ): ControllerVisibilityOptionList {
        val normalizedMode =
            if (scope == Scope.GLOBAL) {
                ControllerVisibilityPolicy.normalizeConcreteMode(currentMode)
            } else {
                ControllerVisibilityPolicy.normalizeScopedMode(currentMode)
            }

        val modeValues = mutableListOf<String>()
        val displayLabels = mutableListOf<String>()
        val rawLabels = mutableListOf<String>()

        when (scope) {
            Scope.GLOBAL -> Unit
            Scope.CONTAINER -> {
                modeValues += ControllerVisibilityPolicy.MODE_INHERIT
                displayLabels += context.getString(R.string.controller_visibility_follow_global)
                rawLabels += ""
            }
            Scope.GAME -> {
                modeValues += ControllerVisibilityPolicy.MODE_INHERIT
                displayLabels += context.getString(R.string.controller_visibility_follow_parent)
                rawLabels += ""
            }
        }

        modeValues += ControllerVisibilityPolicy.MODE_ALL
        displayLabels += context.getString(R.string.controller_visibility_all)
        rawLabels += ""

        modeValues += ControllerVisibilityPolicy.MODE_VIRTUAL_ONLY
        displayLabels += context.getString(R.string.controller_visibility_virtual_only)
        rawLabels += ""

        modeValues += ControllerVisibilityPolicy.MODE_NONE
        displayLabels += context.getString(R.string.controller_visibility_none)
        rawLabels += ""

        val detected =
            ControllerVisibilityPolicy.getAvailablePhysicalControllers(
                context,
                extraSdlControllers,
                normalizedMode,
                currentLabel,
            )

        val nameCounts = detected.groupingBy { it.name }.eachCount()
        val nameSeen = mutableMapOf<String, Int>()
        for (device in detected) {
            val baseName =
                if ((nameCounts[device.name] ?: 0) > 1) {
                    val idx = (nameSeen[device.name] ?: 0) + 1
                    nameSeen[device.name] = idx
                    "${device.name} (#$idx)"
                } else {
                    device.name
                }
            val display =
                if (device.connected) {
                    baseName
                } else {
                    context.getString(R.string.controller_visibility_disconnected_fmt, baseName)
                }
            modeValues += device.toModeValue()
            displayLabels += display
            rawLabels += device.name
        }

        val idx = modeValues.indexOf(normalizedMode).let { if (it >= 0) it else 0 }
        return ControllerVisibilityOptionList(
            modeValues = modeValues,
            displayLabels = displayLabels,
            rawLabels = rawLabels,
            selectedIndex = idx,
        )
    }
}
