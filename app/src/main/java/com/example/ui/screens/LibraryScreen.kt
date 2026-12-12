package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.PatchedApkRecord
import com.example.model.PermissionReadiness
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LibraryScreen(
    readiness: PermissionReadiness,
    records: List<PatchedApkRecord>,
    onOpenUnknownSourcesSettings: () -> Unit,
    onRequestCameraPermission: () -> Unit,
    onOpenBrokerApp: (String?) -> Unit,
    onOpenMonadoGuide: () -> Unit,
    onInstallClick: (PatchedApkRecord) -> Unit,
    onExportClick: (PatchedApkRecord) -> Unit,
    onInspectDiffClick: (PatchedApkRecord) -> Unit,
    onDeleteClick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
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
            item(key = "permissions_section") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Android Permissions",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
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
                            PermissionRow(
                                icon = Icons.Rounded.InstallMobile,
                                title = stringResource(R.string.permission_install_title),
                                detail = if (readiness.canInstallPackages) {
                                    "Allowed — ready to launch the package installer"
                                } else {
                                    "Required to install patched APKs from this app"
                                },
                                granted = readiness.canInstallPackages,
                                actionLabel = if (readiness.canInstallPackages) null else "Grant",
                                actionTag = "grant_install_permission_button",
                                onAction = onOpenUnknownSourcesSettings,
                            )

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            PermissionRow(
                                icon = Icons.Rounded.CameraAlt,
                                title = stringResource(R.string.permission_camera_title),
                                detail = if (readiness.hasCameraPermission) {
                                    "Camera access granted for hand tracking"
                                } else {
                                    "Optional — used for optical hand-tracking calibration"
                                },
                                granted = readiness.hasCameraPermission,
                                actionLabel = if (readiness.hasCameraPermission) null else "Allow",
                                actionTag = "request_camera_permission_button",
                                onAction = onRequestCameraPermission,
                            )

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            PermissionRow(
                                icon = Icons.Rounded.Explore,
                                title = stringResource(R.string.permission_sensors_title),
                                detail = when {
                                    readiness.hasGyroscopeHardware && readiness.hasRotationVectorHardware ->
                                        "High-rate gyroscope & rotation sensor available"
                                    readiness.hasGyroscopeHardware ->
                                        "Gyroscope detected (standard rate)"
                                    else ->
                                        "No hardware gyroscope detected (touch-drag fallback active)"
                                },
                                granted = readiness.hasGyroscopeHardware || readiness.hasRotationVectorHardware,
                                actionLabel = null,
                                actionTag = "",
                                onAction = {},
                            )

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            PermissionRow(
                                icon = Icons.Rounded.ViewInAr,
                                title = stringResource(R.string.permission_openxr_title),
                                detail = if (readiness.hasVrHeadtrackingFeature) {
                                    "System reports native VR headtracking support"
                                } else {
                                    "Standard phone/tablet — patched APKs inject Khronos OpenXR 1.1 loader & broker queries"
                                },
                                granted = true,
                                actionLabel = null,
                                actionTag = "",
                                onAction = {},
                            )
                        }
                    }
                }
            }

            item(key = "openxr_compositor_section") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Phone OpenXR Compositor & 32-Bit Support",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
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
                            PermissionRow(
                                icon = Icons.Rounded.Layers,
                                title = "OpenXR Runtime Broker",
                                detail = if (readiness.hasOpenXrRuntimeBroker) {
                                    "Installed (${readiness.openXrBrokerPackage ?: "system"}) — routes patched OpenXR apps to your active phone compositor."
                                } else {
                                    "Not installed — install Khronos OpenXR Runtime Broker so patched OpenXR/Quest games can connect to Monado on a phone."
                                },
                                granted = readiness.hasOpenXrRuntimeBroker,
                                actionLabel = if (readiness.hasOpenXrRuntimeBroker) "Open" else "Get",
                                actionTag = "openxr_broker_action_button",
                                onAction = { onOpenBrokerApp(readiness.openXrBrokerPackage) },
                            )

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            PermissionRow(
                                icon = Icons.Rounded.ViewInAr,
                                title = "OpenXR Phone Compositor (Monado)",
                                detail = if (readiness.detectedOpenXrRuntimes.isNotEmpty()) {
                                    "Active runtime(s): ${readiness.detectedOpenXrRuntimes.joinToString(", ")}"
                                } else {
                                    "No phone OpenXR compositor detected yet. Install Monado Android (open-source Cardboard/gyro compositor) and select it in the Runtime Broker."
                                },
                                granted = readiness.detectedOpenXrRuntimes.isNotEmpty(),
                                actionLabel = if (readiness.detectedOpenXrRuntimes.isNotEmpty()) null else "Monado",
                                actionTag = "openxr_monado_action_button",
                                onAction = onOpenMonadoGuide,
                            )

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            PermissionRow(
                                icon = Icons.Rounded.Memory,
                                title = "32-Bit ARM (armeabi-v7a) Hardware",
                                detail = if (readiness.supports32BitArm) {
                                    "Supported natively (${readiness.supportedAbis.joinToString(", ")}) — 32-bit games patch, upgrade targetSdk, and run directly."
                                } else {
                                    "64-bit-only ARMv9 CPU (${readiness.supportedAbis.joinToString(", ")}). 32-bit-only APKs require a 32-bit translator/container (ZettaBridge, Armbat, or VPhoneOS) or an arm64-v8a build."
                                },
                                granted = readiness.supports32BitArm,
                                actionLabel = null,
                                actionTag = "",
                                onAction = {},
                            )
                        }
                    }
                }
            }

            item(key = "vault_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Patched APKs", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "${records.size} saved",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (records.isEmpty()) {
                item(key = "empty_vault") {
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Inventory2,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(34.dp),
                            )
                            Spacer(Modifier.height(10.dp))
                            Text("No patched APKs yet", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "Patched and signed APKs from the Patcher tab will appear here for easy reinstalling or exporting.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else {
                items(records, key = { it.id }) { record ->
                    PatchedRecordCard(
                        record = record,
                        onInstallClick = { onInstallClick(record) },
                        onExportClick = { onExportClick(record) },
                        onInspectDiffClick = { onInspectDiffClick(record) },
                        onDeleteClick = { onDeleteClick(record.id) },
                    )
                }
            }

            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    detail: String,
    granted: Boolean,
    actionLabel: String?,
    actionTag: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            color = if (granted) MaterialTheme.colorScheme.tertiaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.size(36.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = if (granted) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(text = title, style = MaterialTheme.typography.titleSmall)
                Icon(
                    imageVector = if (granted) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                    contentDescription = if (granted) "Ready" else "Action needed",
                    tint = if (granted) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(15.dp),
                )
            }
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (actionLabel != null) {
            OutlinedButton(
                onClick = onAction,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag(actionTag),
            ) {
                Text(actionLabel, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun PatchedRecordCard(
    record: PatchedApkRecord,
    onInstallClick: () -> Unit,
    onExportClick: () -> Unit,
    onInspectDiffClick: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    val dateLabel = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(record.createdAtEpochMs))

    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.appLabel,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${record.packageName} • v${record.versionName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onDeleteClick) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Delete patched APK",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = record.configSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "${formatBytes(record.sizeBytes)} • $dateLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onInstallClick,
                    modifier = Modifier
                        .weight(1.3f)
                        .height(44.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.tertiary,
                        contentColor = MaterialTheme.colorScheme.onTertiary,
                    ),
                ) {
                    Icon(Icons.Rounded.InstallMobile, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Install", style = MaterialTheme.typography.labelLarge)
                }
                OutlinedButton(
                    onClick = onExportClick,
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Export")
                }
                IconButton(onClick = onInspectDiffClick) {
                    Icon(
                        imageVector = Icons.Rounded.Code,
                        contentDescription = "View manifest changes",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
fun ManifestDiffDialog(
    record: PatchedApkRecord,
    onDismiss: () -> Unit,
) {
    val diff = record.diff
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("Patched Manifest & Assets", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = record.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DiffSection(
                    title = "Added Permissions (${diff.addedPermissions.size})",
                    entries = diff.addedPermissions.ifEmpty { listOf("Already present in original APK") },
                )
                DiffSection(
                    title = "Added Features (${diff.addedFeatures.size})",
                    entries = diff.addedFeatures.map { "$it (required=false)" }
                        .ifEmpty { listOf("Already present in original APK") },
                )
                DiffSection(
                    title = "Added VR Metadata (${diff.addedMetaData.size})",
                    entries = diff.addedMetaData.map { (k, v) -> "$k = $v" }
                        .ifEmpty { listOf("Already present in original APK") },
                )
                DiffSection(
                    title = "Injected Assets (${diff.injectedAssets.size})",
                    entries = diff.injectedAssets,
                )
                DiffSection(
                    title = "Signing Certificate (SHA-256)",
                    entries = listOf(record.certSha256),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}

@Composable
private fun DiffSection(title: String, entries: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                entries.forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
