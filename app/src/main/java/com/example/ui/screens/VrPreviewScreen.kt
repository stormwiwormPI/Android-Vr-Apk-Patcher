package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.model.SensorTelemetry
import com.example.model.VrPatchConfig
import com.example.ui.components.PreviewHandGesture
import com.example.ui.components.StereoLensCanvas
import java.util.Locale

@Composable
fun VrPreviewScreen(
    config: VrPatchConfig,
    telemetry: SensorTelemetry,
    onUpdateConfig: ((VrPatchConfig) -> VrPatchConfig) -> Unit,
    onRecenter: () -> Unit,
    onEnterImmersive: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var manualYawOffset by remember { mutableFloatStateOf(0f) }
    var manualPitchOffset by remember { mutableFloatStateOf(0f) }
    var leftGesture by remember { mutableStateOf(PreviewHandGesture.OPEN_PALM) }
    var rightGesture by remember { mutableStateOf(PreviewHandGesture.OPEN_PALM) }
    var leftTriggerClicks by remember { mutableIntStateOf(0) }
    var rightTriggerClicks by remember { mutableIntStateOf(0) }

    val effectiveYaw = telemetry.yawDeg + manualYawOffset
    val effectivePitch = (telemetry.pitchDeg + manualPitchOffset).coerceIn(-80f, 80f)

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "live_viewport") {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Column {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(228.dp)
                                .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)),
                        ) {
                            StereoLensCanvas(
                                config = config,
                                yawDeg = effectiveYaw,
                                pitchDeg = effectivePitch,
                                rollDeg = telemetry.rollDeg,
                                leftHandGesture = leftGesture,
                                rightHandGesture = rightGesture,
                                showHudElements = true,
                                onManualDrag = { dyaw, dpitch ->
                                    manualYawOffset = (manualYawOffset + dyaw).coerceIn(-120f, 120f)
                                    manualPitchOffset = (manualPitchOffset + dpitch).coerceIn(-65f, 65f)
                                },
                                modifier = Modifier.testTag("vr_preview_canvas"),
                            )

                            Surface(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(10.dp),
                                color = Color(0xCC1A2029),
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Sensors,
                                        contentDescription = "Sensor status",
                                        tint = if (telemetry.isLive) Color(0xFF72C39F) else Color(0xFF93C5FD),
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = if (telemetry.isLive) "Gyro active (${telemetry.gyroRateHz} Hz)" else "Drag to look around",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFFE8EDF3),
                                    )
                                }
                            }
                        }

                        // Tidy telemetry & actions footer inside the same card
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TelemetryStat("Yaw", String.format(Locale.US, "%+.1f°", effectiveYaw))
                            TelemetryStat("Pitch", String.format(Locale.US, "%+.1f°", effectivePitch))
                            TelemetryStat("Roll", String.format(Locale.US, "%+.1f°", telemetry.rollDeg))
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    manualYawOffset = 0f
                                    manualPitchOffset = 0f
                                    onRecenter()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(46.dp)
                                    .testTag("recenter_gyro_button"),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Icon(Icons.Rounded.CenterFocusStrong, contentDescription = null, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Recenter", style = MaterialTheme.typography.labelLarge)
                            }

                            Button(
                                onClick = onEnterImmersive,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(46.dp)
                                    .testTag("immersive_vr_button"),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Icon(Icons.Rounded.OpenInFull, contentDescription = null, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Fullscreen VR", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }

            item(key = "hand_gesture_test") {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Dual Hand Controllers (Left & Right)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = "Separate OpenXR left & right controllers. Thumb + index pinch triggers a click at ${(config.pinchTriggerThreshold * 100).toInt()}% threshold.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        if (config.dualHandControllers) {
                            HandControllerControlRow(
                                sideCode = "L",
                                title = "Left Hand Controller",
                                openXrPath = "/user/hand/left",
                                accentColor = Color(0xFF3B82F6),
                                selectedGesture = leftGesture,
                                triggerClicks = leftTriggerClicks,
                                pinchToClickEnabled = config.pinchToClick,
                                testTagPrefix = "left_hand",
                                onSelectGesture = { g ->
                                    leftGesture = g
                                    if (g == PreviewHandGesture.PINCH && config.pinchToClick) {
                                        leftTriggerClicks++
                                    }
                                },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }

                        HandControllerControlRow(
                            sideCode = "R",
                            title = "Right Hand Controller",
                            openXrPath = "/user/hand/right",
                            accentColor = Color(0xFF10B981),
                            selectedGesture = rightGesture,
                            triggerClicks = rightTriggerClicks,
                            pinchToClickEnabled = config.pinchToClick,
                            testTagPrefix = "right_hand",
                            onSelectGesture = { g ->
                                rightGesture = g
                                if (g == PreviewHandGesture.PINCH && config.pinchToClick) {
                                    rightTriggerClicks++
                                }
                            },
                        )
                    }
                }
            }

            item(key = "quick_optics_calibration") {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Lens Calibration", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Changes save directly to your active patch configuration.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))

                        OpticsSliderRow(
                            label = "Lens Curvature (k1)",
                            valueText = String.format(Locale.US, "%.2f", config.curvatureK1),
                            value = config.curvatureK1,
                            range = 0f..0.55f,
                            onChange = { v -> onUpdateConfig { it.copy(curvatureK1 = v) } },
                        )
                        OpticsSliderRow(
                            label = "Edge Curve (k2)",
                            valueText = String.format(Locale.US, "%.2f", config.curvatureK2),
                            value = config.curvatureK2,
                            range = 0f..0.45f,
                            onChange = { v -> onUpdateConfig { it.copy(curvatureK2 = v) } },
                        )
                        OpticsSliderRow(
                            label = "Eye Distance (IPD)",
                            valueText = "${String.format(Locale.US, "%.1f", config.ipdMm)} mm",
                            value = config.ipdMm,
                            range = 54f..74f,
                            onChange = { v -> onUpdateConfig { it.copy(ipdMm = v) } },
                        )
                        OpticsSliderRow(
                            label = "Field of View",
                            valueText = "${config.fovDegrees.toInt()}°",
                            value = config.fovDegrees,
                            range = 72f..118f,
                            onChange = { v -> onUpdateConfig { it.copy(fovDegrees = v) } },
                        )
                    }
                }
            }

            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun HandControllerControlRow(
    sideCode: String,
    title: String,
    openXrPath: String,
    accentColor: Color,
    selectedGesture: PreviewHandGesture,
    triggerClicks: Int,
    pinchToClickEnabled: Boolean,
    testTagPrefix: String,
    onSelectGesture: (PreviewHandGesture) -> Unit,
) {
    val isTriggerActive = selectedGesture == PreviewHandGesture.PINCH && pinchToClickEnabled

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                color = accentColor.copy(alpha = 0.16f),
                shape = CircleShape,
                border = BorderStroke(1.dp, accentColor.copy(alpha = 0.65f)),
                modifier = Modifier.size(30.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = sideCode,
                        style = MaterialTheme.typography.labelLarge,
                        color = accentColor,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = openXrPath,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Surface(
                color = if (isTriggerActive) Color(0xFFF59E0B).copy(alpha = 0.18f)
                else MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(999.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.TouchApp,
                        contentDescription = null,
                        tint = if (isTriggerActive) Color(0xFFD97706) else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = if (isTriggerActive) "Trigger Click ($triggerClicks)" else "Clicks: $triggerClicks",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isTriggerActive) Color(0xFFB45309) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PreviewHandGesture.entries.forEach { gesture ->
                val chipLabel = when (gesture) {
                    PreviewHandGesture.OPEN_PALM -> "Open"
                    PreviewHandGesture.PINCH -> if (pinchToClickEnabled) "Pinch • Trigger" else "Pinch"
                    PreviewHandGesture.GRAB -> "Grab • Grip"
                }
                FilterChip(
                    selected = selectedGesture == gesture,
                    onClick = { onSelectGesture(gesture) },
                    label = { Text(chipLabel, style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${testTagPrefix}_${gesture.name.lowercase()}"),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = if (gesture == PreviewHandGesture.PINCH && pinchToClickEnabled) {
                            Color(0xFFF59E0B).copy(alpha = 0.22f)
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                        selectedLabelColor = MaterialTheme.colorScheme.onSurface,
                    ),
                )
            }
        }
    }
}

@Composable
fun ImmersiveVrOverlay(
    config: VrPatchConfig,
    telemetry: SensorTelemetry,
    onRecenter: () -> Unit,
    onExit: () -> Unit,
) {
    BackHandler(onBack = onExit)

    var manualYaw by remember { mutableFloatStateOf(0f) }
    var manualPitch by remember { mutableFloatStateOf(0f) }
    var leftGesture by remember { mutableStateOf(PreviewHandGesture.OPEN_PALM) }
    var rightGesture by remember { mutableStateOf(PreviewHandGesture.OPEN_PALM) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF141920)),
    ) {
        StereoLensCanvas(
            config = config,
            yawDeg = telemetry.yawDeg + manualYaw,
            pitchDeg = (telemetry.pitchDeg + manualPitch).coerceIn(-80f, 80f),
            rollDeg = telemetry.rollDeg,
            leftHandGesture = leftGesture,
            rightHandGesture = rightGesture,
            showHudElements = true,
            onManualDrag = { dyaw, dpitch ->
                manualYaw = (manualYaw + dyaw).coerceIn(-120f, 120f)
                manualPitch = (manualPitch + dpitch).coerceIn(-65f, 65f)
            },
        )

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                color = Color(0xCC1C2128),
                shape = RoundedCornerShape(12.dp),
            ) {
                IconButton(
                    onClick = {
                        manualYaw = 0f
                        manualPitch = 0f
                        onRecenter()
                    },
                    modifier = Modifier.testTag("immersive_recenter_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CenterFocusStrong,
                        contentDescription = "Recenter VR view",
                        tint = Color(0xFFE8EDF3),
                    )
                }
            }
            Surface(
                color = Color(0xCC1C2128),
                shape = RoundedCornerShape(12.dp),
            ) {
                IconButton(
                    onClick = onExit,
                    modifier = Modifier.testTag("immersive_exit_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloseFullscreen,
                        contentDescription = "Exit fullscreen VR preview",
                        tint = Color(0xFFE8EDF3),
                    )
                }
            }
        }

        // Quick Left & Right hand pinch-trigger controls in fullscreen VR preview
        if (config.enableHandTracking) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (config.dualHandControllers) {
                    Surface(
                        onClick = {
                            leftGesture = if (leftGesture == PreviewHandGesture.PINCH) {
                                PreviewHandGesture.OPEN_PALM
                            } else {
                                PreviewHandGesture.PINCH
                            }
                        },
                        color = if (leftGesture == PreviewHandGesture.PINCH) Color(0xDDF59E0B) else Color(0xCC1C2128),
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(1.dp, Color(0xFF60A5FA)),
                        modifier = Modifier.testTag("immersive_left_pinch_button"),
                    ) {
                        Text(
                            text = if (leftGesture == PreviewHandGesture.PINCH) "L Trigger ON" else "L Pinch Trigger",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFF8FAFC),
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        )
                    }
                }
                Surface(
                    onClick = {
                        rightGesture = if (rightGesture == PreviewHandGesture.PINCH) {
                            PreviewHandGesture.OPEN_PALM
                        } else {
                            PreviewHandGesture.PINCH
                        }
                    },
                    color = if (rightGesture == PreviewHandGesture.PINCH) Color(0xDDF59E0B) else Color(0xCC1C2128),
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, Color(0xFF34D399)),
                    modifier = Modifier.testTag("immersive_right_pinch_button"),
                ) {
                    Text(
                        text = if (rightGesture == PreviewHandGesture.PINCH) "R Trigger ON" else "R Pinch Trigger",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFF8FAFC),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TelemetryStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun OpticsSliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.bodySmall)
            Text(valueText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}
