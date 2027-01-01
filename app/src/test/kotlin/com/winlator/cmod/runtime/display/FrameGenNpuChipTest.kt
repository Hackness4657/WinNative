package com.winlator.cmod.runtime.display

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import com.winlator.cmod.shared.framegen.FrameGenEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FrameGenNpuChipTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var savedNpu = false
    private var model by mutableStateOf("3.1")
    private var npuEnabled by mutableStateOf(false)
    private var npuAvailable by mutableStateOf(true)
    private var drawerOpen by mutableStateOf(true)
    private var contentSet = false

    private fun openDrawer() {
        npuEnabled = savedNpu
        drawerOpen = true
        if (!contentSet) {
            contentSet = true
            composeRule.setContent {
                if (drawerOpen) {
                    FrameGenEngineSection(
                        engine = FrameGenEngine.LSFG,
                        lsfgAvailable = true,
                        targetRate = 0,
                        multiplier = 2,
                        flowScale = 70,
                        lsfgModel = model,
                        lsfgV3Available = true,
                        lsfgV4Available = true,
                        disScale = 180,
                        disTargetFps = 0,
                        disDebugFlow = false,
                        maxRefreshRate = 120,
                        paneScale = 1f,
                        onEngineSelected = {},
                        onTargetRateSelected = {},
                        onMultiplierSelected = {},
                        onFlowScaleChanged = {},
                        npuEnabled = npuEnabled,
                        npuAvailable = npuAvailable,
                        onNpuChanged = { enabled ->
                            savedNpu = enabled
                            npuEnabled = enabled
                        },
                        onDisScaleChanged = {},
                        onDisTargetFpsSelected = {},
                        onDisDebugFlowChanged = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun reopenDrawer() {
        drawerOpen = false
        composeRule.waitForIdle()
        openDrawer()
    }

    @Test
    fun tappingNpuChipChecksItAndTheChoiceSurvivesDrawerReopen() {
        savedNpu = false
        model = "3.1"
        npuAvailable = true
        openDrawer()

        composeRule.onNodeWithTag("frame-gen-npu").performClick()
        composeRule.waitForIdle()

        assertTrue(savedNpu)
        composeRule.onNodeWithTag("frame-gen-npu").assertExists()
        composeRule
            .onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "checked"))
            .assertExists()

        reopenDrawer()
        composeRule
            .onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "checked"))
            .assertExists()
        assertEquals(true, savedNpu)
    }

    @Test
    fun npuChipIsShownOnlyForLsfg31() {
        npuAvailable = true
        model = "3.1"
        openDrawer()
        composeRule.onNodeWithTag("frame-gen-npu").assertExists()
        composeRule.onAllNodesWithText("Use the NPU").assertCountEquals(2)

        model = "4.0"
        openDrawer()
        composeRule.onAllNodesWithText("Use the NPU").assertCountEquals(0)

        model = "zerofg"
        openDrawer()
        composeRule.onAllNodesWithText("Use the NPU").assertCountEquals(0)
    }

    @Test
    fun npuChipIsHiddenWhenUnsupportedOnXr() {
        model = "3.1"
        npuAvailable = false
        openDrawer()
        composeRule.onAllNodesWithText("Use the NPU").assertCountEquals(0)
    }

    @Test
    fun savedNpuPreferenceDoesNotRunOutsideLsfg31OrOnXr() {
        assertTrue(FrameGenNpuPolicy.isSupportedOnDevice(isXr = false))
        assertFalse(FrameGenNpuPolicy.isSupportedOnDevice(isXr = true))
        assertTrue(FrameGenNpuPolicy.pathEnabled(preferenceOn = true, model = "3.1", isXr = false))
        assertTrue(FrameGenNpuPolicy.pathEnabled(preferenceOn = true, model = "3.1"))
        assertFalse(FrameGenNpuPolicy.pathEnabled(preferenceOn = true, model = "3.1", isXr = true))
        assertFalse(FrameGenNpuPolicy.pathEnabled(preferenceOn = true, model = "4.0"))
        assertFalse(FrameGenNpuPolicy.pathEnabled(preferenceOn = true, model = "zerofg"))
        assertFalse(FrameGenNpuPolicy.pathEnabled(preferenceOn = false, model = "3.1"))
    }
}
