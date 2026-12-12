package com.example

import android.Manifest
import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.RemoveRedEye
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.RemoveRedEye
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.model.AppTab
import com.example.model.PatchedApkRecord
import com.example.system.PermissionAndInstallManager
import com.example.ui.XrPatcherViewModel
import com.example.ui.screens.ImmersiveVrOverlay
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.ManifestDiffDialog
import com.example.ui.screens.PatcherScreen
import com.example.ui.screens.VrPreviewScreen
import com.example.ui.theme.XrPatcherTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            XrPatcherRoot()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun XrPatcherRoot(
    viewModel: XrPatcherViewModel = viewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }
    var recordPendingExport by remember { mutableStateOf<PatchedApkRecord?>(null) }

    // Keep system status/nav bar icons legible for calm light and dark modes
    SideEffect {
        val window = (view.context as? Activity)?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !uiState.isDarkTheme && !uiState.isImmersiveVrMode
            controller.isAppearanceLightNavigationBars = !uiState.isDarkTheme && !uiState.isImmersiveVrMode
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.refreshPermissions()
                    if (uiState.selectedTab == AppTab.VR_PREVIEW || uiState.isImmersiveVrMode) {
                        viewModel.startSensors()
                    }
                }
                Lifecycle.Event.ON_PAUSE -> viewModel.stopSensors()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val importApkLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.importApkFromUri(uri)
    }

    val exportApkLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/vnd.android.package-archive"),
    ) { destUri ->
        val record = recordPendingExport
        recordPendingExport = null
        if (destUri != null && record != null) {
            viewModel.exportRecordToUri(record, destUri)
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        viewModel.refreshPermissions()
    }

    LaunchedEffect(uiState.statusMessage, uiState.errorMessage) {
        val msg = uiState.errorMessage ?: uiState.statusMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBannerMessages()
        }
    }

    BackHandler(enabled = uiState.selectedTab != AppTab.PATCHER && !uiState.isImmersiveVrMode) {
        viewModel.selectTab(AppTab.PATCHER)
    }

    val startExport: (PatchedApkRecord) -> Unit = { record ->
        recordPendingExport = record
        exportApkLauncher.launch("${record.packageName}_openxr.apk")
    }

    val openUnknownSourcesSettings: () -> Unit = {
        context.startActivity(PermissionAndInstallManager.createUnknownSourcesSettingsIntent(context))
    }

    val uninstallOriginalPackage: (String) -> Unit = { pkg ->
        context.startActivity(PermissionAndInstallManager.createUninstallPackageIntent(pkg))
    }

    XrPatcherTheme(darkTheme = uiState.isDarkTheme) {
        if (uiState.isImmersiveVrMode) {
            ImmersiveVrOverlay(
                config = uiState.config,
                telemetry = uiState.sensorTelemetry,
                onRecenter = viewModel::recenterSensors,
                onExit = { viewModel.setImmersiveVrMode(false) },
            )
            return@XrPatcherTheme
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useNavRail = maxWidth >= 680.dp

            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                topBar = {
                    Column {
                        TopAppBar(
                            title = {
                                Column {
                                    Text(
                                        text = stringResource(R.string.app_name),
                                        style = MaterialTheme.typography.titleLarge,
                                    )
                                    Text(
                                        text = when (uiState.selectedTab) {
                                            AppTab.PATCHER -> "OpenXR APK Patcher"
                                            AppTab.VR_PREVIEW -> "VR Optics & Sensor Preview"
                                            AppTab.LIBRARY -> "Permissions & Patched APKs"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            actions = {
                                IconButton(
                                    onClick = viewModel::toggleTheme,
                                    modifier = Modifier.testTag("toggle_theme_button"),
                                ) {
                                    Icon(
                                        imageVector = if (uiState.isDarkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                                        contentDescription = if (uiState.isDarkTheme) "Switch to light mode" else "Switch to dark mode",
                                    )
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleContentColor = MaterialTheme.colorScheme.onSurface,
                            ),
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                },
                bottomBar = {
                    if (!useNavRail) {
                        Column {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.surface,
                                tonalElevation = 0.dp,
                            ) {
                                AppTab.entries.forEach { tab ->
                                    val selected = uiState.selectedTab == tab
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { viewModel.selectTab(tab) },
                                        icon = {
                                            Icon(
                                                imageVector = tabIcon(tab, selected),
                                                contentDescription = stringResource(tabLabelRes(tab)),
                                            )
                                        },
                                        label = { Text(stringResource(tabLabelRes(tab))) },
                                        modifier = Modifier.testTag("nav_${tab.name.lowercase()}"),
                                    )
                                }
                            }
                        }
                    }
                },
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    if (useNavRail) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surface,
                        ) {
                            AppTab.entries.forEach { tab ->
                                val selected = uiState.selectedTab == tab
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { viewModel.selectTab(tab) },
                                    icon = {
                                        Icon(
                                            imageVector = tabIcon(tab, selected),
                                            contentDescription = stringResource(tabLabelRes(tab)),
                                        )
                                    },
                                    label = { Text(stringResource(tabLabelRes(tab))) },
                                    modifier = Modifier.testTag("rail_${tab.name.lowercase()}"),
                                )
                            }
                        }
                    }

                    Box(modifier = Modifier.weight(1f)) {
                        when (uiState.selectedTab) {
                            AppTab.PATCHER -> PatcherScreen(
                                uiState = uiState,
                                onImportApkClick = {
                                    importApkLauncher.launch(
                                        arrayOf(
                                            "application/vnd.android.package-archive",
                                            "application/octet-stream",
                                            "*/*",
                                        )
                                    )
                                },
                                onUpdateConfig = viewModel::updateConfig,
                                onApplyPreset = viewModel::applyOpticsPreset,
                                onPatchAndSignClick = viewModel::patchAndSign,
                                onInstallClick = viewModel::installRecord,
                                onUninstallOriginalClick = uninstallOriginalPackage,
                                onExportClick = startExport,
                                onInspectDiffClick = viewModel::openManifestDiff,
                                onOpenPermissionsTab = { viewModel.selectTab(AppTab.LIBRARY) },
                            )

                            AppTab.VR_PREVIEW -> VrPreviewScreen(
                                config = uiState.config,
                                telemetry = uiState.sensorTelemetry,
                                onUpdateConfig = viewModel::updateConfig,
                                onRecenter = viewModel::recenterSensors,
                                onEnterImmersive = { viewModel.setImmersiveVrMode(true) },
                            )

                            AppTab.LIBRARY -> LibraryScreen(
                                readiness = uiState.readiness,
                                records = uiState.records,
                                onOpenUnknownSourcesSettings = openUnknownSourcesSettings,
                                onRequestCameraPermission = {
                                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                },
                                onOpenBrokerApp = { brokerPkg ->
                                    val launchIntent = brokerPkg?.let {
                                        PermissionAndInstallManager.createLaunchPackageIntent(context, it)
                                    }
                                    if (launchIntent != null) {
                                        context.startActivity(launchIntent)
                                    } else {
                                        context.startActivity(
                                            PermissionAndInstallManager.createOpenUrlIntent(
                                                PermissionAndInstallManager.URL_KHRONOS_RUNTIME_BROKER
                                            )
                                        )
                                    }
                                },
                                onOpenMonadoGuide = {
                                    context.startActivity(
                                        PermissionAndInstallManager.createOpenUrlIntent(
                                            PermissionAndInstallManager.URL_MONADO_ANDROID
                                        )
                                    )
                                },
                                onInstallClick = viewModel::installRecord,
                                onExportClick = startExport,
                                onInspectDiffClick = viewModel::openManifestDiff,
                                onDeleteClick = viewModel::deleteRecord,
                            )
                        }
                    }
                }
            }
        }

        if (uiState.showUnknownSourcesPrompt) {
            AlertDialog(
                onDismissRequest = viewModel::dismissUnknownSourcesPrompt,
                title = { Text("Allow Installing Patched APKs") },
                text = {
                    Text(
                        "Android requires enabling \"Allow from this source\" for XR Patcher before opening the system installer. Once enabled, return here to continue."
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            viewModel.dismissUnknownSourcesPrompt()
                            openUnknownSourcesSettings()
                        },
                        modifier = Modifier.testTag("open_unknown_sources_settings_button"),
                    ) {
                        Text("Open Settings")
                    }
                },
                dismissButton = {
                    TextButton(onClick = viewModel::dismissUnknownSourcesPrompt) {
                        Text("Cancel")
                    }
                },
            )
        }

        uiState.inspectedDiffRecord?.let { record ->
            ManifestDiffDialog(
                record = record,
                onDismiss = viewModel::closeManifestDiff,
            )
        }
    }
}

private fun tabLabelRes(tab: AppTab): Int = when (tab) {
    AppTab.PATCHER -> R.string.nav_patcher
    AppTab.VR_PREVIEW -> R.string.nav_preview
    AppTab.LIBRARY -> R.string.nav_library
}

private fun tabIcon(tab: AppTab, selected: Boolean) = when (tab) {
    AppTab.PATCHER -> if (selected) Icons.Rounded.Build else Icons.Outlined.Build
    AppTab.VR_PREVIEW -> if (selected) Icons.Rounded.RemoveRedEye else Icons.Outlined.RemoveRedEye
    AppTab.LIBRARY -> if (selected) Icons.Rounded.Inventory2 else Icons.Outlined.Inventory2
}
