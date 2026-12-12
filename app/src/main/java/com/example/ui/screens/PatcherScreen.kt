package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.PanTool
import androidx.compose.material.icons.rounded.RemoveRedEye
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.AbiCompatibilityMode
import com.example.model.ApkInspectResult
import com.example.model.CompatibilityDiagnostic
import com.example.model.GyroDofMode
import com.example.model.HandTrackingMode
import com.example.model.PatchStepLog
import com.example.model.PatchedApkRecord
import com.example.model.StepStatus
import com.example.model.VrCompatibilityMode
import com.example.model.VrPatchConfig
import com.example.model.WarningSeverity
import com.example.system.PermissionAndInstallManager
import com.example.ui.XrPatcherUiState
import java.util.Locale

@Composable
fun PatcherScreen(
    uiState: XrPatcherUiState,
    onImportApkClick: () -> Unit,
    onUpdateConfig: ((VrPatchConfig) -> VrPatchConfig) -> Unit,
    onApplyPreset: (String) -> Unit,
    onPatchAndSignClick: () -> Unit,
    onInstallClick: (PatchedApkRecord) -> Unit,
    onUninstallOriginalClick: (String) -> Unit,
    onExportClick: (PatchedApkRecord) -> Unit,
    onInspectDiffClick: (PatchedApkRecord) -> Unit,
    onOpenPermissionsTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showOpticsTuning by rememberSaveable { mutableStateOf(false) }
    var showAdvancedTracking by rememberSaveable { mutableStateOf(false) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (!uiState.readiness.canInstallPackages) {
                item(key = "perm_banner") {
                    Surface(
                        onClick = onOpenPermissionsTab,
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("permissions_status_pill"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = "Installer permission notice",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = "Allow \"Install unknown apps\" in Permissions to install patched APKs directly.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            // Step 1: Select APK
            item(key = "step_1_apk") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeader(step = "1", title = "Select APK")
                    ApkSourceCard(
                        importedApk = uiState.importedApk,
                        isImporting = uiState.isImporting,
                        importProgressText = uiState.importProgressText,
                        onImportApkClick = onImportApkClick,
                    )
                }
            }

            // Step 2: Organized VR Features & Optics Settings Group
            item(key = "step_2_config") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeader(step = "2", title = "VR Features & Optics")
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                    ) {
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            // Compatibility Mode (Unity / Unreal / Godot / Meta VR / Any App)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "Compatibility Mode",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                ChipRow(
                                    options = VrCompatibilityMode.entries,
                                    selected = uiState.config.compatibilityMode,
                                    labelOf = { it.label },
                                    onSelect = { mode ->
                                        onUpdateConfig { it.copy(compatibilityMode = mode) }
                                    },
                                )
                                Text(
                                    text = uiState.config.compatibilityMode.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )

                            // OpenXR
                            SettingSwitchRow(
                                icon = Icons.Rounded.ViewInAr,
                                title = "OpenXR Support",
                                subtitle = "Add OpenXR permissions, headtracking & engine-safe VR config",
                                checked = uiState.config.enableOpenXr,
                                testTag = "toggle_openxr",
                                onCheckedChange = { v -> onUpdateConfig { it.copy(enableOpenXr = v) } },
                            )

                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )

                            // Hand Controllers (Hands as 2 Touch Controllers, no 3D hand mesh)
                            SettingSwitchRow(
                                icon = Icons.Rounded.PanTool,
                                title = "Hands as VR Controllers",
                                subtitle = if (uiState.config.dualHandControllers) {
                                    "2 controllers (Left & Right) • Pinch = Trigger Click (no 3D hand mesh)"
                                } else {
                                    "Controller emulation • Pinch = Trigger Click"
                                },
                                checked = uiState.config.enableHandTracking,
                                testTag = "toggle_hand_tracking",
                                onCheckedChange = { v -> onUpdateConfig { it.copy(enableHandTracking = v) } },
                            )

                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )

                            // Gyroscope
                            SettingSwitchRow(
                                icon = Icons.Rounded.Explore,
                                title = "Gyroscope Head Tracking",
                                subtitle = "High-rate rotation sensor fusion (${uiState.config.gyroDofMode.label})",
                                checked = uiState.config.enableGyroscope,
                                testTag = "toggle_gyroscope",
                                onCheckedChange = { v -> onUpdateConfig { it.copy(enableGyroscope = v) } },
                            )

                            // Expandable Tracking Details (keeps main screen calm and uncluttered)
                            if (uiState.config.enableOpenXr || uiState.config.enableHandTracking || uiState.config.enableGyroscope) {
                                ExpandableSubHeader(
                                    label = "Tracking & Runtime Options",
                                    expanded = showAdvancedTracking,
                                    onToggle = { showAdvancedTracking = !showAdvancedTracking },
                                )
                                AnimatedVisibility(visible = showAdvancedTracking) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text(
                                            text = "ARM / Native Library Compatibility",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        ChipRow(
                                            options = AbiCompatibilityMode.entries,
                                            selected = uiState.config.abiMode,
                                            labelOf = { it.label },
                                            onSelect = { m -> onUpdateConfig { it.copy(abiMode = m) } },
                                        )
                                        Text(
                                            text = uiState.config.abiMode.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        CompactToggleRow(
                                            title = "Hybrid Phone + Quest OpenXR Runtime (2 Controllers)",
                                            checked = uiState.config.embedPhoneOpenXrRuntime,
                                            onCheckedChange = { v -> onUpdateConfig { it.copy(embedPhoneOpenXrRuntime = v) } },
                                        )
                                        CompactToggleRow(
                                            title = "Swap Quest OpenXR Loader to Khronos 1.1 (for Monado)",
                                            checked = uiState.config.swapToKhronosOpenXrLoader,
                                            onCheckedChange = { v -> onUpdateConfig { it.copy(swapToKhronosOpenXrLoader = v) } },
                                        )
                                        CompactToggleRow(
                                            title = "Force Extract Native Libs (Legacy 32-bit Fix)",
                                            checked = uiState.config.forceExtractNativeLibs,
                                            onCheckedChange = { v -> onUpdateConfig { it.copy(forceExtractNativeLibs = v) } },
                                        )
                                        CompactToggleRow(
                                            title = "Upgrade Legacy 32-bit targetSdk (<24 → 24)",
                                            checked = uiState.config.bumpLegacyTargetSdkFor32Bit,
                                            onCheckedChange = { v -> onUpdateConfig { it.copy(bumpLegacyTargetSdkFor32Bit = v) } },
                                        )
                                        if (uiState.config.compatibilityMode == VrCompatibilityMode.SAFE_UNIVERSAL) {
                                            CompactToggleRow(
                                                title = "Unity 2D Fallback Boot (Bypass Hard VR Init)",
                                                checked = uiState.config.bypassUnityXrBootCrash,
                                                onCheckedChange = { v -> onUpdateConfig { it.copy(bypassUnityXrBootCrash = v) } },
                                            )
                                        }
                                        if (uiState.config.enableOpenXr && uiState.config.compatibilityMode == VrCompatibilityMode.HEADSET_NATIVE) {
                                            CompactToggleRow(
                                                title = "Force VR-Only Mode (Quest/GearVR)",
                                                checked = uiState.config.forceVrOnlyMode,
                                                onCheckedChange = { v -> onUpdateConfig { it.copy(forceVrOnlyMode = v) } },
                                            )
                                        }
                                        if (uiState.config.enableHandTracking) {
                                            Text(
                                                text = "Hand Tracking & Dual Controllers",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            ChipRow(
                                                options = HandTrackingMode.entries,
                                                selected = uiState.config.handTrackingMode,
                                                labelOf = { it.label },
                                                onSelect = { m -> onUpdateConfig { it.copy(handTrackingMode = m) } },
                                            )
                                            CompactToggleRow(
                                                title = "Dual Hand Controllers (Left & Right)",
                                                checked = uiState.config.dualHandControllers,
                                                onCheckedChange = { v -> onUpdateConfig { it.copy(dualHandControllers = v) } },
                                            )
                                            CompactToggleRow(
                                                title = "Pinch = Trigger Click (Thumb + Index)",
                                                checked = uiState.config.pinchToClick,
                                                onCheckedChange = { v -> onUpdateConfig { it.copy(pinchToClick = v) } },
                                            )
                                            if (uiState.config.pinchToClick) {
                                                LabeledSlider(
                                                    label = "Pinch Trigger Threshold",
                                                    valueText = "${(uiState.config.pinchTriggerThreshold * 100).toInt()}%",
                                                    value = uiState.config.pinchTriggerThreshold,
                                                    valueRange = 0.45f..0.92f,
                                                    onValueChange = { v -> onUpdateConfig { it.copy(pinchTriggerThreshold = v) } },
                                                )
                                            }
                                            CompactToggleRow(
                                                title = "Middle-Finger Pinch = Grip / Grab",
                                                checked = uiState.config.middlePinchGrip,
                                                onCheckedChange = { v -> onUpdateConfig { it.copy(middlePinchGrip = v) } },
                                            )
                                            if (uiState.config.compatibilityMode == VrCompatibilityMode.SAFE_UNIVERSAL) {
                                                CompactToggleRow(
                                                    title = "Camera Optical Hand Tracking Permission",
                                                    checked = uiState.config.injectCameraPermission,
                                                    onCheckedChange = { v -> onUpdateConfig { it.copy(injectCameraPermission = v) } },
                                                )
                                            }
                                        }
                                        if (uiState.config.enableGyroscope) {
                                            Text(
                                                text = "Head Tracking Mode",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            ChipRow(
                                                options = GyroDofMode.entries,
                                                selected = uiState.config.gyroDofMode,
                                                labelOf = { it.label },
                                                onSelect = { m -> onUpdateConfig { it.copy(gyroDofMode = m) } },
                                            )
                                            LabeledSlider(
                                                label = "Gyro Sensitivity",
                                                valueText = String.format(Locale.US, "%.2fx", uiState.config.gyroSensitivity),
                                                value = uiState.config.gyroSensitivity,
                                                valueRange = 0.5f..2.0f,
                                                onValueChange = { v -> onUpdateConfig { it.copy(gyroSensitivity = v) } },
                                            )
                                            CompactToggleRow(
                                                title = "Yaw Drift Correction",
                                                checked = uiState.config.driftCorrection,
                                                onCheckedChange = { v -> onUpdateConfig { it.copy(driftCorrection = v) } },
                                            )
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )

                            // Curved Split-Screen Optics
                            SettingSwitchRow(
                                icon = Icons.Rounded.RemoveRedEye,
                                title = "Curved Split-Screen",
                                subtitle = "Side-by-side stereo lenses • k1=${String.format(Locale.US, "%.2f", uiState.config.curvatureK1)}, IPD ${uiState.config.ipdMm.toInt()}mm",
                                checked = uiState.config.enableSplitScreen,
                                testTag = "toggle_split_screen",
                                onCheckedChange = { v -> onUpdateConfig { it.copy(enableSplitScreen = v) } },
                            )

                            AnimatedVisibility(visible = uiState.config.enableSplitScreen) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    // Quick calm preset pills
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        listOf("Standard", "Comfort", "Wide").forEach { preset ->
                                            OutlinedButton(
                                                onClick = { onApplyPreset(preset) },
                                                modifier = Modifier.weight(1f),
                                                contentPadding = PaddingValues(vertical = 8.dp),
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                            ) {
                                                Text(preset, style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    }

                                    ExpandableSubHeader(
                                        label = "Fine-tune lens curvature & IPD",
                                        expanded = showOpticsTuning,
                                        onToggle = { showOpticsTuning = !showOpticsTuning },
                                        horizontalPadding = 0.dp,
                                    )

                                    AnimatedVisibility(visible = showOpticsTuning) {
                                        Column(
                                            modifier = Modifier.padding(bottom = 12.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            LabeledSlider(
                                                label = "Lens Curvature (k1)",
                                                valueText = String.format(Locale.US, "%.2f", uiState.config.curvatureK1),
                                                value = uiState.config.curvatureK1,
                                                valueRange = 0f..0.55f,
                                                onValueChange = { v -> onUpdateConfig { it.copy(curvatureK1 = v) } },
                                            )
                                            LabeledSlider(
                                                label = "Edge Curve (k2)",
                                                valueText = String.format(Locale.US, "%.2f", uiState.config.curvatureK2),
                                                value = uiState.config.curvatureK2,
                                                valueRange = 0f..0.45f,
                                                onValueChange = { v -> onUpdateConfig { it.copy(curvatureK2 = v) } },
                                            )
                                            LabeledSlider(
                                                label = "Eye Distance (IPD)",
                                                valueText = "${String.format(Locale.US, "%.1f", uiState.config.ipdMm)} mm",
                                                value = uiState.config.ipdMm,
                                                valueRange = 54f..74f,
                                                onValueChange = { v -> onUpdateConfig { it.copy(ipdMm = v) } },
                                            )
                                            LabeledSlider(
                                                label = "Field of View",
                                                valueText = "${uiState.config.fovDegrees.toInt()}°",
                                                value = uiState.config.fovDegrees,
                                                valueRange = 72f..118f,
                                                onValueChange = { v -> onUpdateConfig { it.copy(fovDegrees = v) } },
                                            )
                                            CompactToggleRow(
                                                title = "Chromatic Aberration Fix",
                                                checked = uiState.config.chromaticAberrationFix,
                                                onCheckedChange = { v -> onUpdateConfig { it.copy(chromaticAberrationFix = v) } },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Step 3: Build & Install
            item(key = "step_3_build") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeader(step = "3", title = "Patch & Install")
                    BuildAndInstallCard(
                        hasApk = uiState.importedApk != null,
                        isPatching = uiState.isPatching,
                        steps = uiState.patchSteps,
                        latestRecord = uiState.latestPatchedRecord,
                        onPatchAndSignClick = onPatchAndSignClick,
                        onInstallClick = onInstallClick,
                        onUninstallOriginalClick = onUninstallOriginalClick,
                        onExportClick = onExportClick,
                        onInspectDiffClick = onInspectDiffClick,
                    )
                }
            }

            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun SectionHeader(step: String, title: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(horizontal = 2.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = CircleShape,
            modifier = Modifier.size(22.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = step,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApkSourceCard(
    importedApk: ApkInspectResult?,
    isImporting: Boolean,
    importProgressText: String?,
    onImportApkClick: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            if (isImporting) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = importProgressText ?: "Importing APK...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            if (importedApk == null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Android,
                                contentDescription = "APK package",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "No APK or bundle selected", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Choose any .apk, .apks, or .xapk file (Unity, Unreal Engine, Godot, Meta VR, or standard Android apps).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onImportApkClick,
                    enabled = !isImporting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("import_apk_button"),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.action_import_apk), style = MaterialTheme.typography.labelLarge)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Android,
                                contentDescription = "Selected APK",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = importedApk.appLabel,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = importedApk.packageName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(
                        onClick = onImportApkClick,
                        enabled = !isImporting,
                        modifier = Modifier.testTag("import_apk_button"),
                    ) {
                        Text("Change")
                    }
                }

                Spacer(Modifier.height(12.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    InfoPill("v${importedApk.versionName}")
                    InfoPill(formatBytes(importedApk.sizeBytes))
                    InfoPill(importedApk.detectedEngine)
                    InfoPill("SDK ${importedApk.minSdk}–${importedApk.targetSdk}")
                    if (importedApk.nativeAbis.isNotEmpty()) {
                        InfoPill(importedApk.nativeAbis.joinToString(", "))
                    }
                    if (importedApk.isSplitBundle) {
                        InfoPill("Split Bundle")
                    }
                }

                if (importedApk.diagnostics.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        importedApk.diagnostics.forEach { diag ->
                            DiagnosticNoticeBox(diag)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticNoticeBox(diagnostic: CompatibilityDiagnostic) {
    val containerColor = when (diagnostic.severity) {
        WarningSeverity.CRITICAL -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
        WarningSeverity.WARNING -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
        WarningSeverity.INFO -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    }
    val contentColor = when (diagnostic.severity) {
        WarningSeverity.CRITICAL -> MaterialTheme.colorScheme.onErrorContainer
        WarningSeverity.WARNING -> MaterialTheme.colorScheme.onSecondaryContainer
        WarningSeverity.INFO -> MaterialTheme.colorScheme.onPrimaryContainer
    }
    val icon = when (diagnostic.severity) {
        WarningSeverity.CRITICAL -> Icons.Rounded.ErrorOutline
        WarningSeverity.WARNING -> Icons.Rounded.WarningAmber
        WarningSeverity.INFO -> Icons.Rounded.Info
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = diagnostic.title,
                tint = contentColor,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(17.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = diagnostic.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                )
                Text(
                    text = diagnostic.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.9f),
                )
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            color = if (checked) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.size(36.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = if (checked) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
        )
    }
}

@Composable
private fun ExpandableSubHeader(
    label: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    horizontalPadding: androidx.compose.ui.unit.Dp = 16.dp,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = horizontalPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = if (expanded) "Collapse" else "Expand",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun BuildAndInstallCard(
    hasApk: Boolean,
    isPatching: Boolean,
    steps: List<PatchStepLog>,
    latestRecord: PatchedApkRecord?,
    onPatchAndSignClick: () -> Unit,
    onInstallClick: (PatchedApkRecord) -> Unit,
    onUninstallOriginalClick: (String) -> Unit,
    onExportClick: (PatchedApkRecord) -> Unit,
    onInspectDiffClick: (PatchedApkRecord) -> Unit,
) {
    val context = LocalContext.current

    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Button(
                onClick = onPatchAndSignClick,
                enabled = hasApk && !isPatching,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("patch_and_sign_button"),
                shape = RoundedCornerShape(12.dp),
            ) {
                if (isPatching) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("Patching & Signing...", style = MaterialTheme.typography.labelLarge)
                } else {
                    Icon(Icons.Rounded.Build, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (hasApk) stringResource(R.string.action_patch_sign) else "Select an APK first",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            if (steps.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    steps.forEach { step ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            when (step.status) {
                                StepStatus.RUNNING -> CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                StepStatus.SUCCESS -> Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "Done",
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(17.dp),
                                )
                                StepStatus.ERROR -> Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = "Error",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(17.dp),
                                )
                                StepStatus.WARNING -> Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = "Warning",
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(17.dp),
                                )
                                StepStatus.PENDING -> Box(
                                    modifier = Modifier
                                        .padding(horizontal = 4.dp)
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.outline),
                                )
                            }
                            Column {
                                Text(text = step.title, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = step.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (latestRecord != null) {
                val isSelfApk = PermissionAndInstallManager.isSelfPackage(context, latestRecord.packageName)
                Spacer(Modifier.height(16.dp))
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = "Ready to install (${formatBytes(latestRecord.sizeBytes)})",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (isSelfApk) {
                                "This test build uses XR Patcher's own package ID so Android won't overwrite this running app with a different signature. Import any other .apk to install it, or export/inspect this build below."
                            } else {
                                "Zipaligned (4B/16KB) and signed (v1 + v2). If an older copy of ${latestRecord.appLabel} is installed, uninstall it first so signatures don't conflict."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = { onInstallClick(latestRecord) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("install_patched_apk_button"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.tertiary,
                                contentColor = MaterialTheme.colorScheme.onTertiary,
                            ),
                        ) {
                            Icon(Icons.Rounded.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.action_install_apk), style = MaterialTheme.typography.labelLarge)
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { onExportClick(latestRecord) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .testTag("export_patched_apk_button"),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Export")
                            }
                            OutlinedButton(
                                onClick = { onInspectDiffClick(latestRecord) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .testTag("inspect_manifest_diff_button"),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Icon(Icons.Rounded.Code, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Changes")
                            }
                        }
                        if (!isSelfApk) {
                            Spacer(Modifier.height(4.dp))
                            TextButton(
                                onClick = { onUninstallOriginalClick(latestRecord.packageName) },
                                modifier = Modifier.align(Alignment.End),
                            ) {
                                Text("Uninstall original copy first", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = label, style = MaterialTheme.typography.bodySmall)
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChipRow(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { item ->
            FilterChip(
                selected = item == selected,
                onClick = { onSelect(item) },
                label = { Text(labelOf(item), style = MaterialTheme.typography.labelMedium) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
            )
        }
    }
}

@Composable
private fun InfoPill(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

fun formatBytes(bytes: Long): String {
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    return when {
        mb >= 1.0 -> String.format(Locale.US, "%.2f MB", mb)
        kb >= 1.0 -> String.format(Locale.US, "%.1f KB", kb)
        else -> "$bytes B"
    }
}
