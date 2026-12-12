package com.example.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.PatchedApkRepository
import com.example.model.ApkInspectResult
import com.example.model.AppTab
import com.example.model.PatchStepLog
import com.example.model.PatchedApkRecord
import com.example.model.PermissionReadiness
import com.example.model.SensorTelemetry
import com.example.model.StepStatus
import com.example.model.VrPatchConfig
import com.example.patcher.ApkPatcherEngine
import com.example.system.GyroSensorController
import com.example.system.PermissionAndInstallManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class XrPatcherUiState(
    val selectedTab: AppTab = AppTab.PATCHER,
    val config: VrPatchConfig = VrPatchConfig(),
    val importedApk: ApkInspectResult? = null,
    val isImporting: Boolean = false,
    val isPatching: Boolean = false,
    val patchSteps: List<PatchStepLog> = emptyList(),
    val latestPatchedRecord: PatchedApkRecord? = null,
    val records: List<PatchedApkRecord> = emptyList(),
    val readiness: PermissionReadiness = PermissionReadiness(),
    val sensorTelemetry: SensorTelemetry = SensorTelemetry(),
    val inspectedDiffRecord: PatchedApkRecord? = null,
    val pendingInstallRecord: PatchedApkRecord? = null,
    val showUnknownSourcesPrompt: Boolean = false,
    val isImmersiveVrMode: Boolean = false,
    val isDarkTheme: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

class XrPatcherViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val engine = ApkPatcherEngine(appContext)
    private val repository = PatchedApkRepository(appContext)
    private val gyroController = GyroSensorController(appContext)

    private val _uiState = MutableStateFlow(XrPatcherUiState())
    val uiState: StateFlow<XrPatcherUiState> = _uiState.asStateFlow()

    init {
        refreshPermissions()
        viewModelScope.launch {
            repository.configFlow.collect { savedConfig ->
                _uiState.update { it.copy(config = savedConfig) }
            }
        }
        viewModelScope.launch {
            val loaded = repository.loadRecords()
            _uiState.update { it.copy(records = loaded) }
        }
        viewModelScope.launch {
            gyroController.telemetry.collect { telemetry ->
                _uiState.update { it.copy(sensorTelemetry = telemetry) }
            }
        }
    }

    fun toggleTheme() {
        _uiState.update { it.copy(isDarkTheme = !it.isDarkTheme) }
    }

    fun selectTab(tab: AppTab) {
        _uiState.update { it.copy(selectedTab = tab) }
        if (tab == AppTab.VR_PREVIEW) {
            gyroController.start()
        } else if (!_uiState.value.isImmersiveVrMode) {
            gyroController.stop()
        }
    }

    fun setImmersiveVrMode(enabled: Boolean) {
        _uiState.update { it.copy(isImmersiveVrMode = enabled) }
        if (enabled) {
            gyroController.start()
        } else if (_uiState.value.selectedTab != AppTab.VR_PREVIEW) {
            gyroController.stop()
        }
    }

    fun startSensors() = gyroController.start()

    fun stopSensors() = gyroController.stop()

    fun recenterSensors() = gyroController.recenter()

    fun refreshPermissions() {
        val readiness = PermissionAndInstallManager.checkReadiness(appContext)
        val pending = _uiState.value.pendingInstallRecord
        _uiState.update {
            it.copy(
                readiness = readiness,
                showUnknownSourcesPrompt = if (readiness.canInstallPackages) false else it.showUnknownSourcesPrompt,
            )
        }
        if (readiness.canInstallPackages && pending != null) {
            _uiState.update { it.copy(pendingInstallRecord = null) }
            installRecord(pending)
        }
    }

    fun updateConfig(transform: (VrPatchConfig) -> VrPatchConfig) {
        val updated = transform(_uiState.value.config)
        _uiState.update { it.copy(config = updated) }
        viewModelScope.launch {
            repository.saveConfig(updated)
        }
    }

    fun applyOpticsPreset(name: String) {
        updateConfig { current ->
            when (name) {
                "Standard", "Cardboard" -> current.copy(
                    enableSplitScreen = true,
                    curvatureK1 = 0.22f,
                    curvatureK2 = 0.22f,
                    ipdMm = 63.0f,
                    fovDegrees = 90f,
                )
                "Comfort", "Quest-Style" -> current.copy(
                    enableSplitScreen = true,
                    curvatureK1 = 0.16f,
                    curvatureK2 = 0.12f,
                    ipdMm = 64.0f,
                    fovDegrees = 100f,
                )
                "Wide", "Wide Curved" -> current.copy(
                    enableSplitScreen = true,
                    curvatureK1 = 0.32f,
                    curvatureK2 = 0.24f,
                    ipdMm = 65.0f,
                    fovDegrees = 110f,
                )
                else -> current
            }
        }
    }

    fun importApkFromUri(uri: Uri) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isImporting = true,
                    errorMessage = null,
                    statusMessage = null,
                    patchSteps = emptyList(),
                    latestPatchedRecord = null,
                )
            }
            try {
                val (localFile, displayName) = copyUriToWorkspace(uri)
                val inspected = engine.inspectApk(localFile, displayName)
                _uiState.update {
                    it.copy(
                        isImporting = false,
                        importedApk = inspected,
                        statusMessage = "Loaded ${inspected.appLabel} (${inspected.packageName})",
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isImporting = false,
                        errorMessage = "Could not import APK: ${t.message ?: t.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun patchAndSign() {
        val target = _uiState.value.importedApk ?: return
        if (_uiState.value.isPatching) return
        val config = _uiState.value.config

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isPatching = true,
                    errorMessage = null,
                    statusMessage = null,
                    latestPatchedRecord = null,
                )
            }
            try {
                val record = engine.patchAndSignApk(
                    inspectResult = target,
                    config = config,
                    onStepUpdate = { steps ->
                        _uiState.update { it.copy(patchSteps = steps) }
                    },
                )
                val updatedRecords = repository.addRecord(record)
                _uiState.update {
                    it.copy(
                        isPatching = false,
                        latestPatchedRecord = record,
                        records = updatedRecords,
                        statusMessage = "Patched & signed ${record.appLabel} with OpenXR VR support.",
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val reason = t.message ?: t.javaClass.simpleName
                _uiState.update { state ->
                    val failedSteps = state.patchSteps.map { step ->
                        if (step.status == StepStatus.RUNNING) {
                            step.copy(status = StepStatus.ERROR, detail = reason)
                        } else {
                            step
                        }
                    }
                    state.copy(
                        isPatching = false,
                        patchSteps = failedSteps,
                        errorMessage = reason,
                    )
                }
            }
        }
    }

    fun installRecord(record: PatchedApkRecord) {
        val result = PermissionAndInstallManager.launchApkInstaller(appContext, File(record.outputPath))
        result.onSuccess { launched ->
            if (launched) {
                _uiState.update {
                    it.copy(
                        showUnknownSourcesPrompt = false,
                        pendingInstallRecord = null,
                        statusMessage = "Opened Android Package Installer for ${record.appLabel}.",
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        pendingInstallRecord = record,
                        showUnknownSourcesPrompt = true,
                    )
                }
            }
        }.onFailure { err ->
            _uiState.update {
                it.copy(errorMessage = "Installer error: ${err.message}")
            }
        }
    }

    fun dismissUnknownSourcesPrompt() {
        _uiState.update { it.copy(showUnknownSourcesPrompt = false) }
    }

    fun exportRecordToUri(record: PatchedApkRecord, destUri: Uri) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val src = File(record.outputPath)
                    require(src.exists()) { "Patched APK file no longer exists." }
                    appContext.contentResolver.openOutputStream(destUri)?.use { out ->
                        src.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("Unable to open destination file.")
                }
                _uiState.update {
                    it.copy(statusMessage = "Exported ${record.appLabel} patched APK.")
                }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(errorMessage = "Export failed: ${ex.message}")
                }
            }
        }
    }

    fun deleteRecord(recordId: String) {
        viewModelScope.launch {
            val updated = repository.deleteRecord(recordId)
            _uiState.update { state ->
                state.copy(
                    records = updated,
                    latestPatchedRecord = if (state.latestPatchedRecord?.id == recordId) null else state.latestPatchedRecord,
                    statusMessage = "Removed patched APK from vault.",
                )
            }
        }
    }

    fun openManifestDiff(record: PatchedApkRecord) {
        _uiState.update { it.copy(inspectedDiffRecord = record) }
    }

    fun closeManifestDiff() {
        _uiState.update { it.copy(inspectedDiffRecord = null) }
    }

    fun clearBannerMessages() {
        _uiState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    private suspend fun copyUriToWorkspace(uri: Uri): Pair<File, String> = withContext(Dispatchers.IO) {
        var displayName = "imported_app.apk"
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    }
                }
            }

        val importDir = File(appContext.filesDir, "imports").apply { mkdirs() }
        importDir.listFiles()?.forEach { it.delete() }
        val sanitized = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val lower = sanitized.lowercase()
        val hasArchiveExt = lower.endsWith(".apk") ||
            lower.endsWith(".apks") ||
            lower.endsWith(".xapk") ||
            lower.endsWith(".apkm") ||
            lower.endsWith(".zip")
        val destFile = File(importDir, if (hasArchiveExt) sanitized else "$sanitized.apk")

        appContext.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().buffered(64 * 1024).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: error("Unable to read selected file.")

        destFile to displayName
    }

    override fun onCleared() {
        super.onCleared()
        gyroController.stop()
    }
}
