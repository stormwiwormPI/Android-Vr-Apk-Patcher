package com.example.model

enum class HandTrackingMode(val label: String, val metaValue: String) {
    STANDARD("Standard 30Hz", "LOW"),
    HIGH("High 60Hz", "HIGH"),
    MAX_OPTICAL("Optical 90Hz V2", "MAX"),
}

enum class GyroDofMode(val label: String, val code: String) {
    DOF_3("3DoF Head Rotation", "3dof_rot"),
    NECK_MODEL_6DOF("6DoF Neck Model Fusion", "6dof_neck"),
}

enum class VrCompatibilityMode(val label: String, val description: String) {
    SAFE_UNIVERSAL(
        label = "Game-Safe Universal",
        description = "Safe for Unity, Unreal, Godot & phone games. Avoids GearVR/Oculus flags that crash games without native VR plugins.",
    ),
    HEADSET_NATIVE(
        label = "Quest / Native HMD",
        description = "Adds Oculus/Quest headset metadata & focus-aware flags for standalone OpenXR headsets.",
    ),
}

enum class AbiCompatibilityMode(val label: String, val description: String) {
    AUTO_ALL_ARM(
        label = "Auto (All Complete)",
        description = "Keeps all complete CPU architectures (arm64-v8a, armeabi-v7a, x86_64) and only removes broken/partial ABI folders.",
    ),
    FORCE_ARMEABI_V7A(
        label = "32-bit armeabi-v7a",
        description = "Forces 32-bit ARM mode when available (fixes mixed-ABI crashes on older Unity & ARMv7 games).",
    ),
    PREFER_ARM64(
        label = "64-bit arm64-v8a",
        description = "Keeps 64-bit arm64-v8a libraries for modern 64-bit-only Android phones.",
    ),
}

enum class WarningSeverity {
    INFO,
    WARNING,
    CRITICAL,
}

data class CompatibilityDiagnostic(
    val title: String,
    val detail: String,
    val severity: WarningSeverity,
)

data class VrPatchConfig(
    val enableOpenXr: Boolean = true,
    val swapToKhronosOpenXrLoader: Boolean = false,
    val compatibilityMode: VrCompatibilityMode = VrCompatibilityMode.SAFE_UNIVERSAL,
    val abiMode: AbiCompatibilityMode = AbiCompatibilityMode.AUTO_ALL_ARM,
    val forceExtractNativeLibs: Boolean = false,
    val bumpLegacyTargetSdkFor32Bit: Boolean = true,
    val bypassUnityXrBootCrash: Boolean = false,
    val enableHandTracking: Boolean = true,
    val injectCameraPermission: Boolean = false,
    val dualHandControllers: Boolean = true,
    val handTrackingMode: HandTrackingMode = HandTrackingMode.HIGH,
    val pinchToClick: Boolean = true,
    val pinchTriggerThreshold: Float = 0.72f,
    val middlePinchGrip: Boolean = true,
    val enableGyroscope: Boolean = true,
    val gyroDofMode: GyroDofMode = GyroDofMode.NECK_MODEL_6DOF,
    val gyroSensitivity: Float = 1.0f,
    val driftCorrection: Boolean = true,
    val enableSplitScreen: Boolean = true,
    val curvatureK1: Float = 0.24f,
    val curvatureK2: Float = 0.18f,
    val ipdMm: Float = 63.0f,
    val fovDegrees: Float = 96f,
    val chromaticAberrationFix: Boolean = true,
    val forceVrOnlyMode: Boolean = false,
    val tapScreenToTrigger: Boolean = true,
)

data class ApkInspectResult(
    val sourcePath: String,
    val fileName: String,
    val appLabel: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sizeBytes: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val nativeAbis: List<String>,
    val detectedEngine: String,
    val existingPermissions: List<String>,
    val hasOpenXrLoader: Boolean,
    val hasExistingVrMeta: Boolean,
    val dexCount: Int,
    val entryCount: Int,
    val hasV2SignatureBlock: Boolean,
    val isUnityGame: Boolean = false,
    val extractNativeLibs: Boolean? = null,
    val isSplitBundle: Boolean = false,
    val splitApkPaths: List<String> = emptyList(),
    val splitSummary: String? = null,
    val hasMissingNativeSplits: Boolean = false,
    val hasPairIpProtection: Boolean = false,
    val hasQuestExclusiveRuntime: Boolean = false,
    val hasIncompleteAbiMix: Boolean = false,
    val diagnostics: List<CompatibilityDiagnostic> = emptyList(),
)

data class ManifestPatchDiff(
    val addedPermissions: List<String> = emptyList(),
    val addedFeatures: List<String> = emptyList(),
    val addedMetaData: List<Pair<String, String>> = emptyList(),
    val injectedAssets: List<String> = emptyList(),
    val manifestBinaryModified: Boolean = false,
)

enum class StepStatus {
    PENDING,
    RUNNING,
    SUCCESS,
    WARNING,
    ERROR,
}

data class PatchStepLog(
    val id: String,
    val title: String,
    val detail: String,
    val status: StepStatus,
)

data class PatchedApkRecord(
    val id: String,
    val appLabel: String,
    val packageName: String,
    val versionName: String,
    val outputPath: String,
    val sizeBytes: Long,
    val createdAtEpochMs: Long,
    val certSha256: String,
    val configSummary: String,
    val diff: ManifestPatchDiff,
)

data class SensorTelemetry(
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val gyroRateHz: Int = 0,
    val hasGyroscope: Boolean = false,
    val hasRotationVector: Boolean = false,
    val hasAccelerometer: Boolean = false,
    val isLive: Boolean = false,
)

data class PermissionReadiness(
    val canInstallPackages: Boolean = false,
    val hasCameraPermission: Boolean = false,
    val hasGyroscopeHardware: Boolean = false,
    val hasRotationVectorHardware: Boolean = false,
    val hasCameraHardware: Boolean = false,
    val hasVrHeadtrackingFeature: Boolean = false,
    val supportsHighRateSensors: Boolean = true,
    val hasOpenXrRuntimeBroker: Boolean = false,
    val openXrBrokerPackage: String? = null,
    val detectedOpenXrRuntimes: List<String> = emptyList(),
    val supports32BitArm: Boolean = true,
    val supportedAbis: List<String> = emptyList(),
)

enum class AppTab {
    PATCHER,
    VR_PREVIEW,
    LIBRARY,
}
