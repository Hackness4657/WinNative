package com.winlator.cmod.runtime.display

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.winlator.cmod.R
import com.winlator.cmod.runtime.system.NativePerfTuning
import com.winlator.cmod.runtime.system.PerformanceTuningPolicy
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private data class PerfHelpContent(
    val title: String,
    val body: String,
)

@Composable
internal fun PerformancePaneContent(
    state: XServerDrawerState,
    listener: XServerDrawerActionListener,
) {
    var activeHelp by remember { mutableStateOf<PerfHelpContent?>(null) }
    var gpuMhz by remember { mutableIntStateOf(0) }

    LaunchedEffect(state.perfAdrenoAvailable) {
        if (!state.perfAdrenoAvailable) {
            gpuMhz = 0
            return@LaunchedEffect
        }
        while (true) {
            gpuMhz =
                try {
                    NativePerfTuning.nativeReadGpuClockMhz()
                } catch (_: Throwable) {
                    0
                }
            delay(1000L)
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val paneScale = computePaneScale(maxHeight)
        CompositionLocalProvider(LocalPaneScale provides paneScale) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = (12f * paneScale).dp, vertical = (12f * paneScale).dp),
                    verticalArrangement = Arrangement.spacedBy((10f * paneScale).dp),
                ) {
                    // Header card
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy((8f * paneScale).dp),
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .size((32f * paneScale).dp)
                                    .clip(RoundedCornerShape((8f * paneScale).dp))
                                    .background(DrawerAccent.copy(alpha = 0.18f))
                                    .border(1.dp, DrawerAccent.copy(alpha = 0.4f), RoundedCornerShape((8f * paneScale).dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Bolt,
                                contentDescription = null,
                                tint = DrawerAccent,
                                modifier = Modifier.size((18f * paneScale).dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.session_drawer_performance_title),
                                color = DrawerTextPrimary,
                                fontSize = (15f * paneScale).sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.session_drawer_performance_subtitle),
                                color = DrawerTextSecondary,
                                fontSize = (11f * paneScale).sp,
                            )
                        }
                    }

                    // Live telemetry badge (GPU MHz + Big cores)
                    if (state.perfTotalCoreCount > 0) {
                        val telemetryText =
                            if (gpuMhz > 0) {
                                stringResource(
                                    R.string.session_drawer_performance_telemetry,
                                    gpuMhz,
                                    state.perfBigCoreCount,
                                    state.perfTotalCoreCount,
                                )
                            } else {
                                stringResource(
                                    R.string.session_drawer_performance_telemetry_cores_only,
                                    state.perfBigCoreCount,
                                    state.perfTotalCoreCount,
                                )
                            }
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape((8f * paneScale).dp))
                                    .background(PaneInnerResting)
                                    .border(1.dp, RestingCardBorder, RoundedCornerShape((8f * paneScale).dp))
                                    .padding(horizontal = (10f * paneScale).dp, vertical = (6f * paneScale).dp),
                        ) {
                            Text(
                                text = telemetryText,
                                color = DrawerAccent,
                                fontSize = (11f * paneScale).sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }

                    // Panel opacity slider (35% - 100%)
                    val opacityClamped =
                        state.perfPanelOpacityPercent.coerceIn(
                            PerformanceTuningPolicy.PANEL_OPACITY_MIN,
                            PerformanceTuningPolicy.PANEL_OPACITY_MAX,
                        )
                    NavSliderRow(
                        label = stringResource(R.string.session_drawer_performance_panel_opacity),
                        valueText = "$opacityClamped%",
                        value = opacityClamped.toFloat(),
                        valueRange =
                            PerformanceTuningPolicy.PANEL_OPACITY_MIN.toFloat()..
                                PerformanceTuningPolicy.PANEL_OPACITY_MAX.toFloat(),
                        steps =
                            (PerformanceTuningPolicy.PANEL_OPACITY_MAX - PerformanceTuningPolicy.PANEL_OPACITY_MIN) / 5 - 1,
                        adjustStep = 5f,
                        onValueChange = { raw ->
                            val snapped =
                                ((raw / 5f).roundToInt() * 5).coerceIn(
                                    PerformanceTuningPolicy.PANEL_OPACITY_MIN,
                                    PerformanceTuningPolicy.PANEL_OPACITY_MAX,
                                )
                            if (snapped != opacityClamped) {
                                listener.onPerformancePanelOpacityChanged(snapped)
                            }
                        },
                    )

                    ThinDivider()

                    PaneSectionLabel(stringResource(R.string.session_drawer_performance_quick_no_root))

                    // 1. Sustained Performance Mode
                    val sustainedTitle = stringResource(R.string.session_drawer_performance_sustained_title)
                    val sustainedHelp = stringResource(R.string.session_drawer_performance_sustained_help)
                    PerfToggleCard(
                        title = sustainedTitle,
                        description =
                            if (state.perfSustainedSupported) {
                                stringResource(R.string.session_drawer_performance_sustained_desc)
                            } else {
                                stringResource(R.string.session_drawer_performance_sustained_unsupported)
                            },
                        checked = state.perfSustainedMode,
                        enabled = state.perfSustainedSupported,
                        usingGlobalDefault = state.perfSustainedUsingGlobal,
                        paneScale = paneScale,
                        onCheckedChange = listener::onPerformanceSustainedChanged,
                        onResetToGlobal = {
                            listener.onPerformanceResetOverride(PerformanceTuningPolicy.EXTRA_SUSTAINED)
                        },
                        onHelpClick = { activeHelp = PerfHelpContent(sustainedTitle, sustainedHelp) },
                    )

                    // 2. Thread Priority Boost
                    val priorityTitle = stringResource(R.string.session_drawer_performance_priority_title)
                    val priorityHelp = stringResource(R.string.session_drawer_performance_priority_help)
                    PerfToggleCard(
                        title = priorityTitle,
                        description = stringResource(R.string.session_drawer_performance_priority_desc),
                        checked = state.perfThreadPriorityBoost,
                        enabled = true,
                        usingGlobalDefault = state.perfThreadPriorityUsingGlobal,
                        paneScale = paneScale,
                        onCheckedChange = listener::onPerformanceThreadPriorityChanged,
                        onResetToGlobal = {
                            listener.onPerformanceResetOverride(PerformanceTuningPolicy.EXTRA_THREAD_PRIORITY)
                        },
                        onHelpClick = { activeHelp = PerfHelpContent(priorityTitle, priorityHelp) },
                    )

                    // 3. Prefer Big Cores
                    val bigCoresTitle = stringResource(R.string.session_drawer_performance_big_cores_title)
                    val bigCoresHelp = stringResource(R.string.session_drawer_performance_big_cores_help)
                    PerfToggleCard(
                        title = bigCoresTitle,
                        description = stringResource(R.string.session_drawer_performance_big_cores_desc),
                        checked = state.perfPreferBigCores,
                        enabled = true,
                        usingGlobalDefault = state.perfPreferBigCoresUsingGlobal,
                        paneScale = paneScale,
                        onCheckedChange = listener::onPerformancePreferBigCoresChanged,
                        onResetToGlobal = {
                            listener.onPerformanceResetOverride(PerformanceTuningPolicy.EXTRA_PREFER_BIG_CORES)
                        },
                        onHelpClick = { activeHelp = PerfHelpContent(bigCoresTitle, bigCoresHelp) },
                    )

                    // 4. Lock GPU to max clock (Adreno KGSL no-root)
                    val gpuTitle = stringResource(R.string.session_drawer_performance_gpu_max_title)
                    val gpuHelp = stringResource(R.string.session_drawer_performance_gpu_max_help)
                    PerfToggleCard(
                        title = gpuTitle,
                        description =
                            if (state.perfAdrenoAvailable) {
                                stringResource(R.string.session_drawer_performance_gpu_max_desc_adreno)
                            } else {
                                stringResource(R.string.session_drawer_performance_gpu_max_desc_unavailable)
                            },
                        checked = state.perfLockGpuMaxClock,
                        enabled = state.perfAdrenoAvailable,
                        usingGlobalDefault = state.perfLockGpuMaxUsingGlobal,
                        paneScale = paneScale,
                        onCheckedChange = listener::onPerformanceLockGpuMaxChanged,
                        onResetToGlobal = {
                            listener.onPerformanceResetOverride(PerformanceTuningPolicy.EXTRA_LOCK_GPU_MAX)
                        },
                        onHelpClick = { activeHelp = PerfHelpContent(gpuTitle, gpuHelp) },
                    )

                    Spacer(Modifier.height((2f * paneScale).dp))

                    // Save current settings as global default
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape((10f * paneScale).dp))
                                .background(DrawerAccent.copy(alpha = 0.14f))
                                .border(
                                    1.dp,
                                    DrawerAccent.copy(alpha = 0.45f),
                                    RoundedCornerShape((10f * paneScale).dp),
                                )
                                .paneNavItem(
                                    cornerRadius = (10f * paneScale).dp,
                                    onActivate = listener::onPerformanceSaveAsGlobal,
                                )
                                .clickable { listener.onPerformanceSaveAsGlobal() }
                                .padding(vertical = (9f * paneScale).dp, horizontal = (12f * paneScale).dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.session_drawer_performance_save_as_global),
                            color = DrawerAccent,
                            fontSize = (12f * paneScale).sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                // Inline help modal (works seamlessly on both phone and external AR displays)
                activeHelp?.let { help ->
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.68f))
                                .clickable { activeHelp = null }
                                .padding((14f * paneScale).dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape((14f * paneScale).dp))
                                    .background(DrawerBackground)
                                    .border(
                                        1.dp,
                                        DrawerAccent.copy(alpha = 0.55f),
                                        RoundedCornerShape((14f * paneScale).dp),
                                    )
                                    .clickable(enabled = false) {}
                                    .padding((16f * paneScale).dp),
                            verticalArrangement = Arrangement.spacedBy((10f * paneScale).dp),
                        ) {
                            Text(
                                text = help.title,
                                color = DrawerTextPrimary,
                                fontSize = (14f * paneScale).sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = help.body,
                                color = DrawerTextSecondary,
                                fontSize = (12f * paneScale).sp,
                                lineHeight = (17f * paneScale).sp,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                Button(
                                    onClick = { activeHelp = null },
                                    colors =
                                        ButtonDefaults.buttonColors(
                                            containerColor = DrawerAccent,
                                            contentColor = Color.Black,
                                        ),
                                    shape = RoundedCornerShape((18f * paneScale).dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.session_drawer_performance_got_it),
                                        fontSize = (12f * paneScale).sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PerfToggleCard(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    usingGlobalDefault: Boolean,
    paneScale: Float,
    onCheckedChange: (Boolean) -> Unit,
    onResetToGlobal: () -> Unit,
    onHelpClick: () -> Unit,
) {
    val shape = RoundedCornerShape((12f * paneScale).dp)
    val borderColor = if (checked && enabled) DrawerAccent.copy(alpha = 0.45f) else RestingCardBorder

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(PaneInnerResting)
                .border(1.dp, borderColor, shape)
                .paneNavItem(
                    cornerRadius = (12f * paneScale).dp,
                    onActivate = { if (enabled) onCheckedChange(!checked) },
                )
                .clickable(enabled = enabled) { onCheckedChange(!checked) }
                .padding(horizontal = (12f * paneScale).dp, vertical = (10f * paneScale).dp),
        verticalArrangement = Arrangement.spacedBy((5f * paneScale).dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy((2f * paneScale).dp),
            ) {
                Text(
                    text = title,
                    color = if (enabled) DrawerTextPrimary else DrawerTextSecondary.copy(alpha = 0.55f),
                    fontSize = (13f * paneScale).sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = description,
                    color = DrawerTextSecondary.copy(alpha = if (enabled) 0.9f else 0.5f),
                    fontSize = (11f * paneScale).sp,
                    lineHeight = (15f * paneScale).sp,
                )
            }

            Spacer(Modifier.width((6f * paneScale).dp))

            Box(
                modifier =
                    Modifier
                        .size((26f * paneScale).dp)
                        .clip(CircleShape)
                        .clickable { onHelpClick() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.HelpOutline,
                    contentDescription = title,
                    tint = DrawerTextSecondary,
                    modifier = Modifier.size((17f * paneScale).dp),
                )
            }

            Spacer(Modifier.width((4f * paneScale).dp))

            Switch(
                checked = checked && enabled,
                onCheckedChange = { if (enabled) onCheckedChange(it) },
                enabled = enabled,
                colors =
                    SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = DrawerAccent,
                        uncheckedThumbColor = DrawerTextSecondary,
                        uncheckedTrackColor = DrawerBackground,
                        uncheckedBorderColor = RestingCardBorder,
                    ),
            )
        }

        val statusText =
            if (usingGlobalDefault) {
                "○ " + stringResource(R.string.session_drawer_performance_using_global)
            } else {
                "● " + stringResource(R.string.session_drawer_performance_override_reset)
            }
        Text(
            text = statusText,
            color = if (usingGlobalDefault) DrawerTextSecondary.copy(alpha = 0.72f) else DrawerAccent,
            fontSize = (10.5f * paneScale).sp,
            modifier =
                if (!usingGlobalDefault) {
                    Modifier.clickable { onResetToGlobal() }
                } else {
                    Modifier
                },
        )
    }
}
