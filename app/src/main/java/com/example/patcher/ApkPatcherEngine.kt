package com.example.patcher

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.example.model.AbiCompatibilityMode
import com.example.model.ApkInspectResult
import com.example.model.CompatibilityDiagnostic
import com.example.model.ManifestPatchDiff
import com.example.model.PatchStepLog
import com.example.model.PatchedApkRecord
import com.example.model.StepStatus
import com.example.model.VrCompatibilityMode
import com.example.model.VrPatchConfig
import com.example.model.WarningSeverity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * End-to-end Android APK / Split Bundle (.apk, .apks, .xapk) inspection, binary
 * AndroidManifest.xml patching, ARM/armeabi-v7a ABI normalization, Unity boot.config
 * safe phone launch patching, OpenXR & curved SBS shader injection, zipalign (4B/16KB),
 * and v1+v2 signing engine.
 */
class ApkPatcherEngine(private val context: Context) {

    private val keystoreDir: File get() = File(context.filesDir, "keystore")
    private val patchedDir: File get() = File(context.filesDir, "patched_apks").apply { mkdirs() }
    private val splitWorkspaceDir: File get() = File(context.filesDir, "split_workspace").apply { mkdirs() }

    private val noCompressGameExtensions = listOf(
        ".pak",
        ".obb",
        ".ress",
        ".resource",
        ".assets",
        ".unity3d",
        ".bundle",
        ".unityexp",
        ".pck",
        ".bank",
        ".mp4",
        ".ogg",
        ".wav",
        ".webm",
        ".mp3",
        ".m4a",
    )

    companion object {
        private val SUPPORTED_PHONE_OPENXR_ABIS = setOf(
            "arm64-v8a",
            "armeabi-v7a",
            "x86_64",
        )

        private val DEX_INDEX_REGEX = Regex("^classes(\\d*)\\.dex$", RegexOption.IGNORE_CASE)

        internal fun parseDexIndex(entryName: String): Int? {
            val match = DEX_INDEX_REGEX.matchEntire(entryName) ?: return null
            val num = match.groupValues[1]
            return if (num.isEmpty()) 1 else num.toIntOrNull()
        }

        private val CORE_ENGINE_LIBS = setOf(
            "libunity.so",
            "libmain.so",
            "libil2cpp.so",
            "libue4.so",
            "libunreal.so",
            "libgodot_android.so",
        )

        /**
         * Resolves which native ABI folders under `lib/<abi>/` should be included in the patched APK.
         *
         * Prevents the classic Android/Unity `UnsatisfiedLinkError` crash where a game has core engine
         * `.so` libraries in `armeabi-v7a` alongside an incomplete/orphan `arm64-v8a` folder (or vice
         * versa), which otherwise tricks Android into booting in the wrong bitness and crashing on launch.
         */
        internal fun resolveAllowedAbis(
            libsByAbi: Map<String, Set<String>>,
            mode: AbiCompatibilityMode,
        ): Set<String> {
            if (libsByAbi.isEmpty()) return emptySet()

            // Determine which ABIs actually contain the game's core engine library (if this is a game)
            val abisWithCoreEngine = libsByAbi.filterValues { libs ->
                libs.any { it.lowercase(Locale.US) in CORE_ENGINE_LIBS || it.lowercase(Locale.US).startsWith("libgodot") }
            }.keys

            val completeAbis = if (abisWithCoreEngine.isNotEmpty()) abisWithCoreEngine else libsByAbi.keys

            return when (mode) {
                AbiCompatibilityMode.FORCE_ARMEABI_V7A -> {
                    when {
                        "armeabi-v7a" in completeAbis -> setOf("armeabi-v7a")
                        "armeabi" in completeAbis -> setOf("armeabi")
                        else -> completeAbis
                    }
                }
                AbiCompatibilityMode.PREFER_ARM64 -> {
                    when {
                        "arm64-v8a" in completeAbis -> setOf("arm64-v8a")
                        else -> completeAbis
                    }
                }
                AbiCompatibilityMode.AUTO_ALL_ARM -> {
                    // Keep every complete ABI (arm64-v8a, armeabi-v7a, x86_64, etc.) and only
                    // prune broken/partial ABI folders that lack the core engine .so libraries.
                    completeAbis
                }
            }
        }

        /**
         * Safely patches Unity's `assets/bin/Data/boot.config` to disable hard VR startup init
         * (`vr-enabled=1` -> `vr-enabled=0` and strips `xr-boot-settings=`) so Unity VR games
         * don't abort in `VRDevice::Initialize` when launched on a standard phone without Meta Horizon OS.
         */
        internal fun patchUnityBootConfig(originalBytes: ByteArray): Pair<ByteArray, Boolean> {
            val text = String(originalBytes, StandardCharsets.UTF_8)
            var modified = false
            val lines = text.split("\n").mapNotNull { rawLine ->
                val trimmed = rawLine.trim()
                val crSuffix = if (rawLine.endsWith("\r")) "\r" else ""
                when {
                    trimmed.startsWith("vr-enabled=", ignoreCase = true) && trimmed != "vr-enabled=0" -> {
                        modified = true
                        "vr-enabled=0$crSuffix"
                    }
                    trimmed.startsWith("xr-boot-settings=", ignoreCase = true) -> {
                        modified = true
                        null
                    }
                    else -> rawLine
                }
            }
            if (!modified) return originalBytes to false
            return lines.joinToString("\n").toByteArray(StandardCharsets.UTF_8) to true
        }

        internal fun isQuestXrSubsystemManifest(entryName: String): Boolean {
            val lower = entryName.lowercase(Locale.US)
            if (!lower.startsWith("assets/bin/data/unitysubsystems/")) return false
            if (!lower.endsWith("unitysubsystemsmanifest.json")) return false
            return lower.contains("oculus") ||
                lower.contains("openxr") ||
                lower.contains("meta") ||
                lower.contains("vr") ||
                lower.contains("xr")
        }

        internal fun createManifestPatchRequest(
            inspectResult: ApkInspectResult,
            config: VrPatchConfig,
        ): BinaryXmlPatcher.PatchRequest {
            val perms = mutableListOf<String>()
            val features = mutableListOf<String>()
            val meta = mutableListOf<Pair<String, String>>()
            val boolMeta = mutableListOf<Pair<String, Boolean>>()

            val isHeadsetNative = config.compatibilityMode == VrCompatibilityMode.HEADSET_NATIVE

            if (config.enableOpenXr) {
                perms.add("org.khronos.openxr.permission.OPENXR")
                features.add("android.hardware.vr.headtracking")
                boolMeta.add("openxr.patcher.enabled" to true)
                meta.add("openxr.patcher.compat_mode" to config.compatibilityMode.name.lowercase(Locale.US))

                if (isHeadsetNative) {
                    perms.add("org.khronos.openxr.permission.OPENXR_SYSTEM")
                    meta.add("com.oculus.supportedDevices" to "all")
                    boolMeta.add("com.oculus.vr.focusaware" to true)
                    if (config.forceVrOnlyMode) {
                        meta.add("com.samsung.android.vr.application.mode" to "vr_only")
                    }
                }
            }

            if (config.enableHandTracking) {
                // Treat hands strictly as standard Left & Right VR controllers (no 3D hand mesh /
                // Oculus V2 hand-tracking flags that can break or stall apps expecting Touch controllers).
                if (config.injectCameraPermission) {
                    perms.add("android.permission.CAMERA")
                    features.add("android.hardware.camera")
                }
                meta.add("openxr.patcher.hand_input_mode" to "controllers_only")
                boolMeta.add("openxr.patcher.hand_mesh_disabled" to true)
                boolMeta.add("openxr.patcher.dual_hand_controllers" to config.dualHandControllers)
                boolMeta.add("openxr.patcher.pinch_is_trigger_click" to config.pinchToClick)
                boolMeta.add("openxr.patcher.middle_pinch_grip" to config.middlePinchGrip)
                meta.add("openxr.patcher.pinch_threshold" to String.format(Locale.US, "%.2f", config.pinchTriggerThreshold))
                meta.add("openxr.patcher.left_hand_path" to "/user/hand/left")
                meta.add("openxr.patcher.right_hand_path" to "/user/hand/right")
            }

            if (config.enableGyroscope) {
                perms.add("android.permission.HIGH_SAMPLING_RATE_SENSORS")
                features.add("android.hardware.sensor.gyroscope")
                features.add("android.hardware.sensor.accelerometer")
                meta.add("openxr.patcher.gyro_mode" to config.gyroDofMode.code)
                meta.add("openxr.patcher.gyro_sensitivity" to String.format(Locale.US, "%.2f", config.gyroSensitivity))
                boolMeta.add("openxr.patcher.drift_correction" to config.driftCorrection)
            }

            if (config.enableSplitScreen) {
                meta.add("openxr.patcher.stereo_mode" to "side_by_side_curved")
                meta.add("openxr.patcher.curvature_k1" to String.format(Locale.US, "%.3f", config.curvatureK1))
                meta.add("openxr.patcher.curvature_k2" to String.format(Locale.US, "%.3f", config.curvatureK2))
                meta.add("openxr.patcher.ipd_mm" to String.format(Locale.US, "%.1f", config.ipdMm))
                meta.add("openxr.patcher.fov_deg" to String.format(Locale.US, "%.0f", config.fovDegrees))
                boolMeta.add("openxr.patcher.chromatic_fix" to config.chromaticAberrationFix)
            }

            if (inspectResult.isUnityGame && (config.bypassUnityXrBootCrash || config.injectCameraPermission)) {
                boolMeta.add("unityplayer.SkipPermissionsDialog" to true)
            }

            val isQuestOrOpenXrApp = inspectResult.hasOpenXrLoader || inspectResult.hasExistingVrMeta
            val relaxQuestLibraries = (config.embedPhoneOpenXrRuntime && isQuestOrOpenXrApp) || config.bypassUnityXrBootCrash

            return BinaryXmlPatcher.PatchRequest(
                permissions = perms,
                optionalFeatures = features,
                metaData = meta,
                booleanMetaData = boolMeta,
                stripSplitFlags = inspectResult.isSplitBundle,
                relaxVrRequirements = relaxQuestLibraries,
                ensureLauncherCategory = inspectResult.hasOpenXrLoader && config.embedPhoneOpenXrRuntime,
                softenVrOnlyMode = false,
                forceExtractNativeLibs = config.forceExtractNativeLibs,
                injectOpenXrBrokerQueries = config.enableOpenXr && config.swapToKhronosOpenXrLoader,
                minTargetSdkVersion = if (config.bumpLegacyTargetSdkFor32Bit) 24 else null,
            )
        }
    }

    suspend fun inspectApk(importedFile: File, displayFileName: String): ApkInspectResult = withContext(Dispatchers.IO) {
        require(importedFile.exists() && importedFile.length() > 0) { "APK file does not exist or is empty." }

        val prepared = SplitApkMerger.prepareInput(importedFile, splitWorkspaceDir)
        val baseApk = prepared.baseApk
        val allApksToScan = listOf(baseApk) + prepared.extraSplitApks

        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(baseApk.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(baseApk.absolutePath, flags)
        }

        val appInfo = pkgInfo?.applicationInfo?.apply {
            sourceDir = baseApk.absolutePath
            publicSourceDir = baseApk.absolutePath
        }

        val appLabel = try {
            appInfo?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } ?: displayFileName
            .removeSuffix(".apk")
            .removeSuffix(".apks")
            .removeSuffix(".xapk")
            .removeSuffix(".apkm")
            .removeSuffix(".zip")

        val packageName = pkgInfo?.packageName ?: "unknown.package"
        val versionName = pkgInfo?.versionName ?: "1.0"
        val versionCode = if (pkgInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode
            else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
        } else 1L

        val minSdk = appInfo?.minSdkVersion ?: 24
        val targetSdk = appInfo?.targetSdkVersion ?: 34

        val libsByAbi = linkedMapOf<String, MutableSet<String>>()
        var hasOpenXrLoader = false
        var hasOculusNative = false
        var hasOculusPlatformSdk = false
        var hasUnityLib = false
        var hasUnityData = false
        var hasUnitySubsystems = false
        var hasIl2Cpp = false
        var hasMono = false
        var hasUnreal5 = false
        var hasUnreal4 = false
        var hasUnrealPak = false
        var hasGodot = false
        var hasCocos = false
        var hasFlutter = false
        var hasPairIp = false
        var dexCount = 0
        var entryCount = 0
        var manifestPermissions = pkgInfo?.requestedPermissions?.toList().orEmpty()
        var axmlInfo: BinaryXmlPatcher.InspectInfo? = null

        for ((apkIdx, apkPart) in allApksToScan.withIndex()) {
            ZipFile(apkPart).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    entryCount++
                    val n = e.name
                    val lower = n.lowercase(Locale.US)

                    if (lower.startsWith("lib/") && lower.endsWith(".so")) {
                        val parts = n.split("/")
                        if (parts.size >= 3) {
                            val abi = parts[1]
                            val soName = parts.last().lowercase(Locale.US)
                            libsByAbi.getOrPut(abi) { linkedSetOf() }.add(soName)
                        }
                        if (lower.contains("openxr")) hasOpenXrLoader = true
                        if (lower.contains("ovrplugin") || lower.contains("vrapi") || lower.contains("oculus")) {
                            hasOculusNative = true
                        }
                        if (lower.contains("ovrplatform") || lower.contains("meta.xr") || lower.contains("oculusxr")) {
                            hasOculusPlatformSdk = true
                        }
                        if (lower.endsWith("/libunity.so") || lower.endsWith("/libmain.so")) hasUnityLib = true
                        if (lower.endsWith("/libil2cpp.so")) hasIl2Cpp = true
                        if (lower.contains("libmono")) hasMono = true
                        if (lower.endsWith("/libunreal.so")) hasUnreal5 = true
                        if (lower.endsWith("/libue4.so")) hasUnreal4 = true
                        if (lower.contains("libgodot")) hasGodot = true
                        if (lower.contains("libcocos")) hasCocos = true
                        if (lower.endsWith("/libflutter.so")) hasFlutter = true
                        if (lower.contains("pairip")) hasPairIp = true
                    } else if (lower.startsWith("assets/bin/data/")) {
                        hasUnityData = true
                        if (isQuestXrSubsystemManifest(n)) hasUnitySubsystems = true
                    } else if (lower.startsWith("assets/") && (lower.endsWith(".pak") || lower.endsWith("main.obb.png") || lower.endsWith("ue4commandline.txt"))) {
                        hasUnrealPak = true
                    } else if (lower.startsWith("assets/") && lower.endsWith(".pck")) {
                        hasGodot = true
                    } else if (lower.startsWith("classes") && lower.endsWith(".dex")) {
                        dexCount++
                    } else if (apkIdx == 0 && n == "AndroidManifest.xml") {
                        try {
                            val bytes = zip.getInputStream(e).use { it.readBytes() }
                            axmlInfo = BinaryXmlPatcher.inspect(bytes)
                            if (manifestPermissions.isEmpty()) {
                                manifestPermissions = axmlInfo?.permissions?.toList().orEmpty()
                            }
                        } catch (_: Exception) {
                            // Keep going with PackageManager metadata fallback
                        }
                    }
                }
            }
        }

        val info = axmlInfo
        val abis = libsByAbi.keys.toList()
        val isUnity = hasUnityLib || hasUnityData || (info?.hasUnityActivity == true)
        val isUnreal = hasUnreal5 || hasUnreal4 || hasUnrealPak || (info?.hasUnrealActivity == true)
        val isMetaQuestVr = hasOculusNative || hasOpenXrLoader || (info?.hasMetaQuestManifest == true)
        val hasQuestExclusiveRuntime = hasOculusNative || hasOculusPlatformSdk || (hasOpenXrLoader && (info?.hasMetaQuestManifest == true || hasUnitySubsystems))

        // Check if some ABI folders are missing core engine .so (e.g. armeabi-v7a has libunity.so, arm64-v8a doesn't)
        val abisWithCore = libsByAbi.filterValues { libs ->
            libs.any { it in CORE_ENGINE_LIBS || it.startsWith("libgodot") }
        }.keys
        val hasIncompleteAbiMix = abisWithCore.isNotEmpty() && abisWithCore.size < libsByAbi.size

        val hasExistingVrMeta = isMetaQuestVr || (info?.metaDataNames?.any {
            it.contains("vr", ignoreCase = true) ||
                it.contains("openxr", ignoreCase = true) ||
                it.contains("oculus", ignoreCase = true)
        } == true) || (info?.features?.any { it.contains("vr", ignoreCase = true) } == true)

        val engine = buildString {
            when {
                isUnity -> {
                    append("Unity")
                    if (hasIl2Cpp) append(" (IL2CPP)")
                    else if (hasMono) append(" (Mono)")
                }
                hasUnreal5 -> append("Unreal Engine 5")
                isUnreal -> append("Unreal Engine 4")
                hasGodot -> append("Godot Engine")
                hasCocos -> append("Cocos2d Engine")
                hasFlutter -> append("Flutter")
                abis.isNotEmpty() -> append("Native / C++")
                else -> append("Android JVM")
            }
            if (isMetaQuestVr) append(" • Meta/OpenXR")
        }

        val missingNativeSplits = !prepared.isSplitBundle && (
            ((isUnity && !hasUnityLib) || (isUnreal && !hasUnreal4 && !hasUnreal5)) ||
                ((info?.isSplitRequired == true || info?.hasSplitsMeta == true) && abis.isEmpty())
            )

        val diagnostics = buildDiagnostics(
            isUnity = isUnity,
            isUnreal = isUnreal,
            isMetaQuestVr = isMetaQuestVr,
            hasQuestExclusiveRuntime = hasQuestExclusiveRuntime,
            hasOpenXrLoader = hasOpenXrLoader,
            hasOculusNative = hasOculusNative,
            hasOculusPlatformSdk = hasOculusPlatformSdk,
            hasUnitySubsystems = hasUnitySubsystems,
            prepared = prepared,
            missingNativeSplits = missingNativeSplits,
            hasIncompleteAbiMix = hasIncompleteAbiMix,
            abisWithCore = abisWithCore,
            allAbis = abis,
            hasPairIp = hasPairIp,
            targetSdk = info?.targetSdkVersion ?: targetSdk,
            axmlInfo = info,
        )

        val totalInputSize = if (prepared.isSplitBundle) {
            allApksToScan.sumOf { it.length() }
        } else {
            baseApk.length()
        }

        ApkInspectResult(
            sourcePath = baseApk.absolutePath,
            fileName = displayFileName,
            appLabel = appLabel,
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            sizeBytes = totalInputSize,
            minSdk = minSdk,
            targetSdk = targetSdk,
            nativeAbis = abis,
            detectedEngine = engine,
            existingPermissions = manifestPermissions.distinct().sorted(),
            hasOpenXrLoader = hasOpenXrLoader,
            hasExistingVrMeta = hasExistingVrMeta,
            dexCount = dexCount,
            entryCount = entryCount,
            hasV2SignatureBlock = ApkSigner.hasApkSignatureSchemeV2Block(baseApk),
            isUnityGame = isUnity,
            extractNativeLibs = info?.extractNativeLibs,
            isSplitBundle = prepared.isSplitBundle,
            splitApkPaths = prepared.extraSplitApks.map { it.absolutePath },
            splitSummary = prepared.summary,
            hasMissingNativeSplits = missingNativeSplits,
            hasPairIpProtection = hasPairIp,
            hasQuestExclusiveRuntime = hasQuestExclusiveRuntime,
            hasIncompleteAbiMix = hasIncompleteAbiMix,
            diagnostics = diagnostics,
        )
    }

    private fun buildDiagnostics(
        isUnity: Boolean,
        isUnreal: Boolean,
        isMetaQuestVr: Boolean,
        hasQuestExclusiveRuntime: Boolean,
        hasOpenXrLoader: Boolean,
        hasOculusNative: Boolean,
        hasOculusPlatformSdk: Boolean,
        hasUnitySubsystems: Boolean,
        prepared: SplitApkMerger.ExtractedBundle,
        missingNativeSplits: Boolean,
        hasIncompleteAbiMix: Boolean,
        abisWithCore: Set<String>,
        allAbis: List<String>,
        hasPairIp: Boolean,
        targetSdk: Int,
        axmlInfo: BinaryXmlPatcher.InspectInfo?,
    ): List<CompatibilityDiagnostic> {
        val list = mutableListOf<CompatibilityDiagnostic>()

        if (hasOculusNative && !hasOpenXrLoader) {
            list.add(
                CompatibilityDiagnostic(
                    title = "Uses Meta's older OVRPlugin (no OpenXR loader)",
                    detail = "This game talks to Meta's OVRPlugin directly instead of OpenXR, so the built-in phone VR runtime cannot be attached. The manifest is still relaxed so it installs and launches, but headset rendering, tracking and hands will not work. Newer builds of the same game that use the OpenXR loader patch much better.",
                    severity = WarningSeverity.WARNING,
                )
            )
        }
        if (hasOculusPlatformSdk) {
            list.add(
                CompatibilityDiagnostic(
                    title = "Meta Platform SDK (account / ownership check)",
                    detail = "This game uses the Meta Platform SDK, which checks a Meta account and app ownership on start. Those checks cannot be bypassed by patching, so online games (e.g. Gorilla Tag style multiplayer) may sit on a loading or login screen or close themselves even though VR rendering works.",
                    severity = WarningSeverity.WARNING,
                )
            )
        }

        if (prepared.isSplitBundle) {
            list.add(
                CompatibilityDiagnostic(
                    title = "Split APK bundle ready to merge",
                    detail = "${prepared.summary}. Native ARM libraries & asset packs will be merged into one standalone APK and split flags will be stripped.",
                    severity = WarningSeverity.INFO,
                )
            )
        }

        if (missingNativeSplits) {
            list.add(
                CompatibilityDiagnostic(
                    title = "Missing native game libraries (Split base.apk)",
                    detail = "This looks like an incomplete base.apk without native .so libraries (e.g. libunity.so / libUE4.so). It will crash on launch unless you import the full .apks or .xapk bundle instead.",
                    severity = WarningSeverity.CRITICAL,
                )
            )
        }

        if (hasIncompleteAbiMix) {
            val incomplete = allAbis.filterNot { it in abisWithCore }
            list.add(
                CompatibilityDiagnostic(
                    title = "Mixed ARM ABI crash auto-fix active",
                    detail = "Core engine libraries were found in ${abisWithCore.joinToString(", ")}, while ${incomplete.joinToString(", ")} is incomplete. XR Patcher will automatically prune the broken folder so Android boots the game cleanly without UnsatisfiedLinkError.",
                    severity = WarningSeverity.INFO,
                )
            )
        }

        if (targetSdk in 1 until 24) {
            list.add(
                CompatibilityDiagnostic(
                    title = "Legacy 32-bit targetSdk ($targetSdk) auto-upgrade",
                    detail = "Android 14+ refuses to install older 32-bit games with targetSdk < 23. XR Patcher will bump targetSdkVersion to 24 inside binary AndroidManifest.xml so it installs cleanly.",
                    severity = WarningSeverity.INFO,
                )
            )
        }

        if (hasQuestExclusiveRuntime) {
            list.add(
                CompatibilityDiagnostic(
                    title = "Hybrid Phone + Quest OpenXR Runtime Ready",
                    detail = "Detected ${buildList {
                        if (hasOpenXrLoader) add("OpenXR Loader")
                        if (hasOculusNative) add("Oculus/OVRPlugin")
                        if (hasUnitySubsystems) add("Unity XR Subsystems")
                    }.joinToString(", ")}. Preserves native Quest passthrough via libopenxr_orignl.so on headsets, and automatically activates the built-in stereo compositor with 2 Left/Right hand controllers (Pinch = Trigger, no 3D hand mesh) on Android phones.",
                    severity = WarningSeverity.INFO,
                )
            )
        } else if (isMetaQuestVr) {
            val fixes = mutableListOf<String>()
            if ((axmlInfo?.strictVrRequirementCount ?: 0) > 0) {
                fixes.add("relaxes ${axmlInfo?.strictVrRequirementCount} strict VR/Quest requirement(s)")
            }
            if (axmlInfo?.missingPhoneLauncherCategory == true) {
                fixes.add("adds a phone launcher icon")
            }
            if (axmlInfo?.hasVrOnlyModeMeta == true) {
                fixes.add("softens vr_only -> dual")
            }
            list.add(
                CompatibilityDiagnostic(
                    title = "Meta Quest / OpenXR manifest detected",
                    detail = if (fixes.isNotEmpty()) {
                        "Game-Safe mode automatically ${fixes.joinToString(", ")} without altering native startup loaders."
                    } else {
                        "OpenXR/VR metadata detected — Game-Safe mode preserves native startup loaders."
                    },
                    severity = WarningSeverity.INFO,
                )
            )
        } else if (isUnity || isUnreal) {
            val engineName = if (isUnity) "Unity" else "Unreal Engine"
            list.add(
                CompatibilityDiagnostic(
                    title = "$engineName safe-boot protection active",
                    detail = "Preserves uncompressed game data packs, 16KB-aligned native .so libraries, original extractNativeLibs mode, and startup permissions so the game boots cleanly without hanging.",
                    severity = WarningSeverity.INFO,
                )
            )
        }

        if (prepared.hasEmbeddedObb) {
            list.add(
                CompatibilityDiagnostic(
                    title = "External OBB data detected",
                    detail = "This bundle includes an .obb data file. Keep the OBB in Android/obb/<package>/ after installing.",
                    severity = WarningSeverity.WARNING,
                )
            )
        }

        if (allAbis.isNotEmpty()) {
            val deviceAbis = try {
                Build.SUPPORTED_ABIS?.toList().orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            val supports32Bit = try {
                Build.SUPPORTED_32_BIT_ABIS?.isNotEmpty() ?: true
            } catch (_: Throwable) {
                true
            }
            if (deviceAbis.isNotEmpty() && allAbis.none { it in deviceAbis }) {
                val isArm32Only = allAbis.all { it == "armeabi-v7a" || it == "armeabi" } && !supports32Bit
                list.add(
                    CompatibilityDiagnostic(
                        title = if (isArm32Only) "32-bit armeabi-v7a game on 64-bit-only ARMv9 phone" else "CPU architecture mismatch",
                        detail = if (isArm32Only) {
                            "This APK only contains 32-bit armeabi-v7a machine code, and this phone's ARMv9 CPU removed 32-bit hardware execution (${deviceAbis.joinToString(", ")}). You can still patch & export it for a 32-bit-capable device, run it inside a 32-bit ARM translator/container (like ZettaBridge, Armbat, or VPhoneOS), or import an arm64-v8a build."
                        } else {
                            "APK contains ${allAbis.joinToString(", ")}, while this device supports ${deviceAbis.joinToString(", ")}."
                        },
                        severity = WarningSeverity.CRITICAL,
                    )
                )
            }
        }

        if (hasPairIp) {
            list.add(
                CompatibilityDiagnostic(
                    title = "Google Play license protection (PairIP)",
                    detail = "libpairipcore.so was found. Re-signed copies of Play-protected games may close at launch if Play Integrity checks fail.",
                    severity = WarningSeverity.WARNING,
                )
            )
        }

        return list
    }

    suspend fun patchAndSignApk(
        inspectResult: ApkInspectResult,
        config: VrPatchConfig,
        onStepUpdate: (List<PatchStepLog>) -> Unit,
    ): PatchedApkRecord = withContext(Dispatchers.IO) {
        val steps = mutableListOf(
            PatchStepLog(
                id = "extract",
                title = if (inspectResult.isSplitBundle) "Read & Merge Split APKs" else "Read APK Archive",
                detail = "Indexing entries, normalizing ARM ABIs & preserving 16KB alignment",
                status = StepStatus.RUNNING,
            ),
            PatchStepLog("manifest", "Patch Binary AndroidManifest.xml", "Applying engine-safe OpenXR permissions, features & VR metadata", StepStatus.PENDING),
            PatchStepLog("assets", "Inject VR Optics & Engine Fixes", "Writing curved SBS shader, OpenXR profile & Unity boot fixes", StepStatus.PENDING),
            PatchStepLog("sign", "Zipalign & Sign (APK v1 + v2)", "RSA-2048 X.509 signing block & 4B / 16KB alignment", StepStatus.PENDING),
            PatchStepLog("verify", "Verify Output Package", "Checking PackageManager parser & v2 signature block", StepStatus.PENDING),
        )
        fun emit() = onStepUpdate(steps.toList())
        emit()

        val sourceApk = File(inspectResult.sourcePath)
        require(sourceApk.exists()) { "Imported APK is no longer available." }

        val identity = ApkSigner.loadOrCreateIdentity(keystoreDir)
        val recordId = UUID.randomUUID().toString().take(8)
        val safePkg = inspectResult.packageName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val outputApk = File(patchedDir, "${safePkg}_openxr_${recordId}.apk")

        var patchedManifest: BinaryXmlPatcher.PatchOutput? = null
        var manifestModified = false
        val injectedAssetPaths = mutableListOf<String>()

        val splitFiles = inspectResult.splitApkPaths.map { File(it) }.filter { it.exists() }
        val openZips = mutableListOf<ZipFile>()
        try {
            val baseZip = ZipFile(sourceApk).also { openZips.add(it) }
            val extraSplitZips = splitFiles.map { ZipFile(it).also { z -> openZips.add(z) } }
            val allZips = listOf(baseZip) + extraSplitZips

            // Pass 1: Build complete ABI map, OpenXR loader map, and highest sequential DEX index across all splits
            val libsByAbi = linkedMapOf<String, MutableSet<String>>()
            val abisWithExistingOpenXrLoader = linkedSetOf<String>()
            val abisWithOriginalLoaderBackup = linkedSetOf<String>()
            var maxDexIndex = 1
            for (z in allZips) {
                val en = z.entries()
                while (en.hasMoreElements()) {
                    val name = en.nextElement().name
                    val lower = name.lowercase(Locale.US)
                    parseDexIndex(name)?.let { idx ->
                        if (idx > maxDexIndex) maxDexIndex = idx
                    }
                    if (lower.startsWith("lib/") && lower.endsWith(".so")) {
                        val parts = name.split("/")
                        if (parts.size >= 3) {
                            val abi = parts[1]
                            val soName = parts.last().lowercase(Locale.US)
                            libsByAbi.getOrPut(abi) { linkedSetOf() }.add(soName)
                            if (soName == "libopenxr_loader.so") {
                                abisWithExistingOpenXrLoader.add(abi)
                            } else if (soName == "libopenxr_orignl.so") {
                                abisWithOriginalLoaderBackup.add(abi)
                            }
                        }
                    }
                }
            }
            val allowedAbis = resolveAllowedAbis(libsByAbi, config.abiMode)
            val prunedAbis = libsByAbi.keys - allowedAbis

            val entrySources = mutableListOf<ApkSigner.ApkEntrySource>()
            val seenNames = HashSet<String>()
            var originalManifestBytes: ByteArray? = null
            var patchedBootConfig = false
            var bypassedXrSubsystems = 0

            val isSafeUniversal = config.compatibilityMode == VrCompatibilityMode.SAFE_UNIVERSAL
            val applyUnityPhoneBootFix = isSafeUniversal && config.bypassUnityXrBootCrash && inspectResult.isUnityGame
            // Only swap/wrap libopenxr_loader.so in ABIs that ALREADY shipped an OpenXR loader.
            // Never inject libopenxr_loader.so into non-OpenXR apps.
            val shouldSwapKhronosLoader = config.enableOpenXr &&
                config.swapToKhronosOpenXrLoader &&
                abisWithExistingOpenXrLoader.isNotEmpty()
            val shouldEmbedPhoneOpenXr = config.enableOpenXr &&
                config.embedPhoneOpenXrRuntime &&
                !shouldSwapKhronosLoader &&
                abisWithExistingOpenXrLoader.isNotEmpty()
            val khronosLoaderAbisToInject = if (shouldSwapKhronosLoader) {
                allowedAbis.filter {
                    it in abisWithExistingOpenXrLoader && (it == "arm64-v8a" || it == "armeabi-v7a")
                }.toSet()
            } else {
                emptySet()
            }
            val phoneOpenXrAbisToInject = if (shouldEmbedPhoneOpenXr) {
                allowedAbis.filter {
                    it in abisWithExistingOpenXrLoader && it in SUPPORTED_PHONE_OPENXR_ABIS
                }.toSet()
            } else {
                emptySet()
            }
            val preservedOrigLoaders = linkedMapOf<String, ByteArray>()
            var replacedExistingLoaderCount = 0
            // Always store native .so uncompressed + 16KB aligned (works with both extractNativeLibs=true and false!)
            val forceStoreNativeLibs = true

            fun collectEntriesFromZip(zip: ZipFile, isBase: Boolean) {
                val enumEntries = zip.entries()
                while (enumEntries.hasMoreElements()) {
                    val e = enumEntries.nextElement()
                    if (e.isDirectory) continue
                    val name = e.name
                    if (name.endsWith("/")) continue
                    if (isSignatureEntry(name)) continue
                    if (name.startsWith("assets/openxr_patch/")) continue

                    if (name == "AndroidManifest.xml") {
                        if (isBase && originalManifestBytes == null) {
                            originalManifestBytes = zip.getInputStream(e).use { it.readBytes() }
                        }
                        continue
                    }

                    if (!isBase && name == "resources.arsc") continue

                    val lower = name.lowercase(Locale.US)
                    val isNativeSo = lower.startsWith("lib/") && lower.endsWith(".so")
                    if (isNativeSo && allowedAbis.isNotEmpty()) {
                        val parts = name.split("/")
                        if (parts.size >= 3 && parts[1] !in allowedAbis) {
                            continue
                        }
                        // Preserve original loader as libopenxr_orignl.so (with patched DT_SONAME) when embedding Hybrid Phone OpenXR Runtime
                        if (parts.size >= 3 &&
                            parts[1] in phoneOpenXrAbisToInject &&
                            parts.last().equals("libopenxr_loader.so", ignoreCase = true)
                        ) {
                            val abi = parts[1]
                            if (abi !in abisWithOriginalLoaderBackup && abi !in preservedOrigLoaders) {
                                val origBytes = zip.getInputStream(e).use { it.readBytes() }
                                val (sonamePatched, _) = ElfSonamePatcher.patchSonameInPlace(
                                    elfBytes = origBytes,
                                    oldSoname = "libopenxr_loader.so",
                                    newSoname = "libopenxr_orignl.so",
                                )
                                preservedOrigLoaders[abi] = sonamePatched
                            }
                            replacedExistingLoaderCount++
                            continue
                        }
                        // Replace Meta's vendor-locked libopenxr_loader.so with official Khronos 1.1 loader (opt-in Monado mode)
                        if (parts.size >= 3 &&
                            parts[1] in khronosLoaderAbisToInject &&
                            parts.last().equals("libopenxr_loader.so", ignoreCase = true)
                        ) {
                            replacedExistingLoaderCount++
                            continue
                        }
                    }

                    // In Safe Phone Boot mode, bypass Quest-only UnitySubsystems manifests that abort on phones
                    if (applyUnityPhoneBootFix && isQuestXrSubsystemManifest(name)) {
                        bypassedXrSubsystems++
                        continue
                    }

                    if (!seenNames.add(name)) continue

                    // Patch Unity boot.config safely when in Safe Phone Boot mode
                    if (applyUnityPhoneBootFix && lower == "assets/bin/data/boot.config") {
                        val orig = zip.getInputStream(e).use { it.readBytes() }
                        val (updated, didChange) = patchUnityBootConfig(orig)
                        if (didChange) patchedBootConfig = true
                        entrySources.add(
                            ApkSigner.ApkEntrySource.Memory(
                                name = name,
                                bytes = updated,
                                stored = e.method == ZipEntry.STORED,
                                alignment = 4,
                            )
                        )
                        continue
                    }

                    val isUnityDataPack = lower.startsWith("assets/bin/data/")
                    val isGameNoCompress = isUnityDataPack || noCompressGameExtensions.any { lower.endsWith(it) }
                    val shouldStore = e.method == ZipEntry.STORED ||
                        name == "resources.arsc" ||
                        (isNativeSo && forceStoreNativeLibs) ||
                        (isGameNoCompress && !isBase)

                    entrySources.add(
                        ApkSigner.ApkEntrySource.FromZip(
                            name = name,
                            zipEntry = e,
                            stored = shouldStore,
                            alignment = if (isNativeSo) 16384 else 4,
                            zipFile = zip,
                        )
                    )
                }
            }

            collectEntriesFromZip(baseZip, isBase = true)
            for (splitZip in extraSplitZips) {
                collectEntriesFromZip(splitZip, isBase = false)
            }

            val manifestBytes = originalManifestBytes
                ?: error("AndroidManifest.xml was not found inside the imported APK.")

            val detailParts = buildList {
                add("${entrySources.size + 1} entries")
                if (extraSplitZips.isNotEmpty()) add("merged ${1 + extraSplitZips.size} splits")
                if (allowedAbis.isNotEmpty()) add("ABI: ${allowedAbis.joinToString("+")}")
                if (prunedAbis.isNotEmpty()) add("pruned ${prunedAbis.joinToString(",")}")
            }
            steps[0] = steps[0].copy(
                status = StepStatus.SUCCESS,
                detail = detailParts.joinToString(" • "),
            )
            steps[1] = steps[1].copy(status = StepStatus.RUNNING)
            emit()

            // Step 2: Patch binary AndroidManifest.xml with engine-safe rules
            val patchReq = buildManifestPatchRequest(inspectResult, config)
            val manifestOut = try {
                BinaryXmlPatcher.patch(manifestBytes, patchReq).also {
                    manifestModified = true
                }
            } catch (ex: Exception) {
                throw IllegalStateException("Binary AndroidManifest.xml patching failed: ${ex.message}", ex)
            }
            patchedManifest = manifestOut

            val extraFixNotes = buildList {
                if (manifestOut.addedOpenXrBrokerQueries) add("OpenXR broker <queries>")
                if (manifestOut.bumpedLegacyTargetSdkFrom != null) add("targetSdk ${manifestOut.bumpedLegacyTargetSdkFrom}→24")
                if (manifestOut.forcedExtractNativeLibs) add("extractNativeLibs=true")
                if (manifestOut.relaxedVrRequirementCount > 0) add("relaxed ${manifestOut.relaxedVrRequirementCount} VR reqs")
                if (manifestOut.addedLauncherCategory) add("added launcher icon")
                if (manifestOut.softenedVrOnlyMode) add("vr_only→dual")
                if (manifestOut.strippedSplitFlags) add("stripped split flags")
            }
            val fixSuffix = if (extraFixNotes.isNotEmpty()) " • ${extraFixNotes.joinToString(", ")}" else ""
            steps[1] = steps[1].copy(
                status = StepStatus.SUCCESS,
                detail = "+${manifestOut.addedPermissions.size} perms, " +
                    "+${manifestOut.addedFeatures.size} features, " +
                    "+${manifestOut.addedMetaData.size} meta$fixSuffix",
            )

            entrySources.add(
                0,
                ApkSigner.ApkEntrySource.Memory(
                    name = "AndroidManifest.xml",
                    bytes = manifestOut.patchedBytes,
                    stored = false,
                )
            )

            // Step 3: Inject OpenXR VR bridge profile, runtime layer descriptor, and GLSL curvature shader
            steps[2] = steps[2].copy(status = StepStatus.RUNNING)
            emit()

            val vrProfileAsset = "assets/openxr_patch/vr_profile.json"
            val shaderAsset = "assets/openxr_patch/sbs_barrel_distortion.glsl"
            val runtimeAsset = "assets/openxr_patch/openxr_runtime_layer.json"
            val handBindingsAsset = "assets/openxr_patch/dual_hand_controller_bindings.json"

            entrySources.add(
                ApkSigner.ApkEntrySource.Memory(
                    name = vrProfileAsset,
                    bytes = buildVrProfileJson(inspectResult, config).toByteArray(StandardCharsets.UTF_8),
                    stored = false,
                )
            )
            injectedAssetPaths.add(vrProfileAsset)

            if (config.enableHandTracking) {
                entrySources.add(
                    ApkSigner.ApkEntrySource.Memory(
                        name = handBindingsAsset,
                        bytes = buildDualHandControllerBindingsJson(config).toByteArray(StandardCharsets.UTF_8),
                        stored = false,
                    )
                )
                injectedAssetPaths.add(handBindingsAsset)
            }

            if (config.enableSplitScreen) {
                entrySources.add(
                    ApkSigner.ApkEntrySource.Memory(
                        name = shaderAsset,
                        bytes = buildBarrelDistortionGlsl(config).toByteArray(StandardCharsets.UTF_8),
                        stored = false,
                    )
                )
                injectedAssetPaths.add(shaderAsset)
            }

            if (config.enableOpenXr) {
                entrySources.add(
                    ApkSigner.ApkEntrySource.Memory(
                        name = runtimeAsset,
                        bytes = buildOpenXrLayerJson(config).toByteArray(StandardCharsets.UTF_8),
                        stored = false,
                    )
                )
                injectedAssetPaths.add(runtimeAsset)
            }

            // Inject Built-In Hybrid Phone OpenXR Runtime (native passthrough on Quest/Monado + phone stereo compositor)
            val injectedHybridAbis = mutableListOf<String>()
            var injectedBridgeDexName: String? = null
            for (abi in phoneOpenXrAbisToInject) {
                val hybridBytes = runCatching {
                    context.assets.open("phone_openxr_runtime/$abi/libopenxr_loader.so").use { it.readBytes() }
                }.getOrNull()
                if (hybridBytes != null && hybridBytes.isNotEmpty()) {
                    preservedOrigLoaders[abi]?.let { origBackupBytes ->
                        val backupPath = "lib/$abi/libopenxr_orignl.so"
                        if (seenNames.add(backupPath)) {
                            entrySources.add(
                                ApkSigner.ApkEntrySource.Memory(
                                    name = backupPath,
                                    bytes = origBackupBytes,
                                    stored = true,
                                    alignment = 16384,
                                )
                            )
                            injectedAssetPaths.add("$backupPath (preserved native loader)")
                        }
                    }
                    val targetEntryPath = "lib/$abi/libopenxr_loader.so"
                    entrySources.add(
                        ApkSigner.ApkEntrySource.Memory(
                            name = targetEntryPath,
                            bytes = hybridBytes,
                            stored = true,
                            alignment = 16384,
                        )
                    )
                    injectedHybridAbis.add(abi)
                    injectedAssetPaths.add("$targetEntryPath (Hybrid Quest+Phone OpenXR)")
                } else {
                    // Fallback: restore original untouched if hybrid asset missing for this ABI
                    preservedOrigLoaders[abi]?.let { origBytes ->
                        val (restored, _) = ElfSonamePatcher.patchSonameInPlace(
                            elfBytes = origBytes,
                            oldSoname = "libopenxr_orignl.so",
                            newSoname = "libopenxr_loader.so",
                        )
                        entrySources.add(
                            ApkSigner.ApkEntrySource.Memory(
                                name = "lib/$abi/libopenxr_loader.so",
                                bytes = restored,
                                stored = true,
                                alignment = 16384,
                            )
                        )
                    }
                }
            }
            if (injectedHybridAbis.isNotEmpty() && abisWithOriginalLoaderBackup.isEmpty()) {
                // Bridge dex files: xr_bridge.dex (+ xr_bridge2.dex ... when MediaPipe classes need several dex files)
                val bridgeAssets = runCatching { context.assets.list("phone_openxr_runtime")?.toList() }
                    .getOrNull().orEmpty()
                    .filter { it.startsWith("xr_bridge") && it.endsWith(".dex") }
                    .sortedWith(compareBy({ it.length }, { it }))
                var nextDexIndex = maxDexIndex + 1
                val injectedDexNames = mutableListOf<String>()
                for (assetName in bridgeAssets) {
                    val dexBytes = runCatching {
                        context.assets.open("phone_openxr_runtime/$assetName").use { it.readBytes() }
                    }.getOrNull()
                    if (dexBytes == null || dexBytes.isEmpty()) continue
                    val dexName = "classes$nextDexIndex.dex"
                    nextDexIndex++
                    if (seenNames.add(dexName)) {
                        entrySources.add(
                            ApkSigner.ApkEntrySource.Memory(
                                name = dexName,
                                bytes = dexBytes,
                                stored = false,
                                alignment = 4,
                            )
                        )
                        injectedDexNames.add(dexName)
                    }
                }
                if (injectedDexNames.isNotEmpty()) {
                    injectedBridgeDexName = injectedDexNames.first()
                    injectedAssetPaths.add(
                        "${injectedDexNames.joinToString(", ")} (PhoneXrOverlay bridge + MediaPipe hand tracking)"
                    )
                }

                // MediaPipe hand-landmark model + native libraries (real 21-point hand tracking)
                val modelBytes = runCatching {
                    context.assets.open("phone_openxr_runtime/hand_landmarker.task").use { it.readBytes() }
                }.getOrNull()
                if (modelBytes != null && modelBytes.isNotEmpty() && config.enableHandTracking) {
                    val modelPath = "assets/xr_patcher/hand_landmarker.task"
                    if (seenNames.add(modelPath)) {
                        entrySources.add(
                            ApkSigner.ApkEntrySource.Memory(
                                name = modelPath,
                                bytes = modelBytes,
                                stored = true,
                                alignment = 4,
                            )
                        )
                        injectedAssetPaths.add("$modelPath (MediaPipe hand model)")
                    }
                    for (abi in injectedHybridAbis) {
                        val libNames = runCatching { context.assets.list("phone_openxr_runtime/$abi")?.toList() }
                            .getOrNull().orEmpty()
                            .filter { it.endsWith(".so") && !it.equals("libopenxr_loader.so", ignoreCase = true) }
                        for (libName in libNames) {
                            val libPath = "lib/$abi/$libName"
                            val libBytes = runCatching {
                                context.assets.open("phone_openxr_runtime/$abi/$libName").use { it.readBytes() }
                            }.getOrNull() ?: continue
                            if (libBytes.isNotEmpty() && seenNames.add(libPath)) {
                                entrySources.add(
                                    ApkSigner.ApkEntrySource.Memory(
                                        name = libPath,
                                        bytes = libBytes,
                                        stored = true,
                                        alignment = 16384,
                                    )
                                )
                                injectedAssetPaths.add("$libPath (MediaPipe)")
                            }
                        }
                    }
                }
            }

            // Inject official Khronos OpenXR 1.1 libopenxr_loader.so strictly when opt-in Monado swap is enabled
            val injectedLoaderAbis = mutableListOf<String>()
            for (abi in khronosLoaderAbisToInject) {
                val loaderBytes = runCatching {
                    context.assets.open("openxr_loaders/$abi/libopenxr_loader.so").use { it.readBytes() }
                }.getOrNull()
                if (loaderBytes != null && loaderBytes.isNotEmpty()) {
                    val targetEntryPath = "lib/$abi/libopenxr_loader.so"
                    entrySources.add(
                        ApkSigner.ApkEntrySource.Memory(
                            name = targetEntryPath,
                            bytes = loaderBytes,
                            stored = true,
                            alignment = 16384,
                        )
                    )
                    injectedLoaderAbis.add(abi)
                    injectedAssetPaths.add(
                        if (replacedExistingLoaderCount > 0) "$targetEntryPath (Khronos 1.1 swap)"
                        else "$targetEntryPath (Khronos 1.1)"
                    )
                }
            }

            val unityNotes = buildList {
                if (injectedHybridAbis.isNotEmpty()) {
                    add("Hybrid Phone+Quest OpenXR (${injectedHybridAbis.joinToString("+")})")
                }
                if (injectedBridgeDexName != null) {
                    add(injectedBridgeDexName)
                }
                if (injectedLoaderAbis.isNotEmpty()) {
                    val verb = if (replacedExistingLoaderCount > 0) "swapped" else "injected"
                    add("$verb Khronos OpenXR loader (${injectedLoaderAbis.joinToString("+")})")
                }
                if (patchedBootConfig) add("boot.config vr-enabled=0")
                if (bypassedXrSubsystems > 0) add("bypassed $bypassedXrSubsystems XR subsystem(s)")
            }
            val unitySuffix = if (unityNotes.isNotEmpty()) " • ${unityNotes.joinToString(", ")}" else ""
            steps[2] = steps[2].copy(
                status = StepStatus.SUCCESS,
                detail = "Prepared ${injectedAssetPaths.size} OpenXR & SBS assets$unitySuffix",
            )

            // Step 4: Stream, Zipalign (4B/16KB) & Sign (APK v1 + v2)
            steps[3] = steps[3].copy(
                status = StepStatus.RUNNING,
                detail = "Streaming ${entrySources.size} entries with RSA-2048 v1+v2 signing...",
            )
            emit()

            ApkSigner.buildAlignedAndSignedApkStreaming(
                sourceZip = baseZip,
                entries = entrySources,
                outputApk = outputApk,
                identity = identity,
                onProgress = { done, total ->
                    steps[3] = steps[3].copy(
                        detail = "Aligning & signing $done / $total entries...",
                    )
                    emit()
                },
            )
        } finally {
            openZips.forEach { runCatching { it.close() } }
        }

        steps[3] = steps[3].copy(
            status = StepStatus.SUCCESS,
            detail = "Signed RSA-2048 v1+v2 (${identity.sha256Fingerprint.take(23)}...)",
        )

        // Step 5: Verify output APK with PackageManager + V2 signature block check
        steps[4] = steps[4].copy(status = StepStatus.RUNNING)
        emit()

        val hasV2 = ApkSigner.hasApkSignatureSchemeV2Block(outputApk)
        require(hasV2) { "APK Signature Scheme v2 verification block check failed." }

        val verifyInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                outputApk.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(
                outputApk.absolutePath,
                PackageManager.GET_PERMISSIONS,
            )
        }
        require(verifyInfo != null) {
            "Android PackageManager rejected the patched manifest structure."
        }

        steps[4] = steps[4].copy(
            status = StepStatus.SUCCESS,
            detail = "Verified valid APK (${verifyInfo.packageName}, v2 block OK)",
        )
        emit()

        val finalManifest = requireNotNull(patchedManifest)
        val diff = ManifestPatchDiff(
            addedPermissions = finalManifest.addedPermissions,
            addedFeatures = finalManifest.addedFeatures,
            addedMetaData = finalManifest.addedMetaData,
            injectedAssets = injectedAssetPaths,
            manifestBinaryModified = manifestModified,
        )

        PatchedApkRecord(
            id = recordId,
            appLabel = inspectResult.appLabel,
            packageName = verifyInfo.packageName ?: inspectResult.packageName,
            versionName = verifyInfo.versionName ?: inspectResult.versionName,
            outputPath = outputApk.absolutePath,
            sizeBytes = outputApk.length(),
            createdAtEpochMs = System.currentTimeMillis(),
            certSha256 = identity.sha256Fingerprint,
            configSummary = buildConfigSummary(config),
            diff = diff,
        )
    }

    private fun isSignatureEntry(name: String): Boolean {
        val upper = name.uppercase(Locale.US)
        if (upper == "STAMP-CERT-SHA256") return true
        if (!upper.startsWith("META-INF/")) return false
        return upper == "META-INF/MANIFEST.MF" ||
            upper.endsWith(".SF") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".EC") ||
            upper.startsWith("META-INF/SIG-")
    }

    internal fun buildManifestPatchRequest(
        inspectResult: ApkInspectResult,
        config: VrPatchConfig,
    ): BinaryXmlPatcher.PatchRequest = createManifestPatchRequest(inspectResult, config)

    private fun buildVrProfileJson(inspect: ApkInspectResult, config: VrPatchConfig): String {
        val root = JSONObject().apply {
            put("schema", "xr_patcher.openxr.v2")
            put("targetPackage", inspect.packageName)
            put("targetVersion", inspect.versionName)
            put("detectedEngine", inspect.detectedEngine)
            put("compatibilityMode", config.compatibilityMode.name)
            put("abiMode", config.abiMode.name)
            put("openxr", JSONObject().apply {
                put("enabled", config.enableOpenXr)
                put("forceVrOnlyMode", config.compatibilityMode == VrCompatibilityMode.HEADSET_NATIVE && config.forceVrOnlyMode)
                put("emulateHmdRuntime", true)
            })
            put("handTracking", JSONObject().apply {
                put("enabled", config.enableHandTracking)
                put("mode", "controllers_only")
                put("render3dHandMesh", false)
                put("dualControllerEmulation", config.dualHandControllers)
                put("separateLeftAndRightHands", config.dualHandControllers)
                put("pinchIsTriggerClick", config.pinchToClick)
                put("pinchTriggerThreshold", config.pinchTriggerThreshold.toDouble())
                put("middlePinchGrip", config.middlePinchGrip)
                put("interactionProfiles", org.json.JSONArray(listOf(
                    "/interaction_profiles/oculus/touch_controller",
                    "/interaction_profiles/khr/simple_controller",
                )))
                put("leftController", JSONObject().apply {
                    put("controllerId", "LEFT_TOUCH_CONTROLLER")
                    put("handedness", "LEFT")
                    put("subactionPath", "/user/hand/left")
                    put("pinchTriggerAction", "/user/hand/left/input/trigger/value")
                    put("pinchClickAction", "/user/hand/left/input/select/click")
                    put("gripAction", "/user/hand/left/input/squeeze/value")
                })
                put("rightController", JSONObject().apply {
                    put("controllerId", "RIGHT_TOUCH_CONTROLLER")
                    put("handedness", "RIGHT")
                    put("subactionPath", "/user/hand/right")
                    put("pinchTriggerAction", "/user/hand/right/input/trigger/value")
                    put("pinchClickAction", "/user/hand/right/input/select/click")
                    put("gripAction", "/user/hand/right/input/squeeze/value")
                })
            })
            put("gyroscope", JSONObject().apply {
                put("enabled", config.enableGyroscope)
                put("dofMode", config.gyroDofMode.code)
                put("sensitivity", config.gyroSensitivity.toDouble())
                put("driftCorrection", config.driftCorrection)
                put("sensorType", "TYPE_ROTATION_VECTOR")
            })
            put("splitScreenOptics", JSONObject().apply {
                put("enabled", config.enableSplitScreen)
                put("layout", "SIDE_BY_SIDE")
                put("barrelDistortionK1", config.curvatureK1.toDouble())
                put("barrelDistortionK2", config.curvatureK2.toDouble())
                put("ipdMm", config.ipdMm.toDouble())
                put("fovDegrees", config.fovDegrees.toDouble())
                put("chromaticAberrationCorrection", config.chromaticAberrationFix)
            })
        }
        return root.toString(2)
    }

    private fun buildDualHandControllerBindingsJson(config: VrPatchConfig): String {
        fun handControllerObj(side: String): JSONObject {
            val base = "/user/hand/$side"
            return JSONObject().apply {
                put("handedness", side.uppercase(Locale.US))
                put("controllerType", "oculus_touch_controller")
                put("render3dHandMesh", false)
                put("subactionPath", base)
                put("emulateTouchController", config.dualHandControllers)
                put("poses", JSONObject().apply {
                    put("aim", "$base/input/aim/pose")
                    put("grip", "$base/input/grip/pose")
                })
                put("bindings", JSONObject().apply {
                    put("index_thumb_pinch_to_trigger_value", if (config.pinchToClick) "$base/input/trigger/value" else "")
                    put("index_thumb_pinch_to_trigger_click", if (config.pinchToClick) "$base/input/select/click" else "")
                    put("index_thumb_pinch_threshold", config.pinchTriggerThreshold.toDouble())
                    put("middle_thumb_pinch_to_grip", if (config.middlePinchGrip) "$base/input/squeeze/value" else "")
                })
            }
        }

        val root = JSONObject().apply {
            put("schema", "xr_patcher.dual_hand_controllers.v2")
            put("mode", "controllers_only")
            put("render3dHandMesh", false)
            put("controllerCount", if (config.dualHandControllers) 2 else 1)
            put("interactionProfiles", org.json.JSONArray(listOf(
                "/interaction_profiles/oculus/touch_controller",
                "/interaction_profiles/khr/simple_controller",
            )))
            put("controllers", org.json.JSONArray().apply {
                put(handControllerObj("left"))
                put(handControllerObj("right"))
            })
        }
        return root.toString(2)
    }

    private fun buildOpenXrLayerJson(config: VrPatchConfig): String {
        val root = JSONObject().apply {
            put("file_format_version", "1.0.0")
            put("api_layer", JSONObject().apply {
                put("name", "XR_APILAYER_XRPATCHER_mobile_vr_bridge")
                put("api_version", "1.0")
                put("implementation_version", "2")
                put("description", "Universal OpenXR sensor, 2 Left/Right VR controllers (hands mapped as controllers, pinch=trigger) & curved SBS stereo layer")
                put("compatibility_mode", config.compatibilityMode.name)
                put("hand_input_mode", "controllers_only")
                put("render_3d_hand_mesh", false)
                put("dual_hand_controllers", config.dualHandControllers)
                put("pinch_is_trigger_click", config.pinchToClick)
                put("enable_gyro_fusion", config.enableGyroscope)
                put("enable_sbs_barrel_warp", config.enableSplitScreen)
            })
        }
        return root.toString(2)
    }

    private fun buildBarrelDistortionGlsl(config: VrPatchConfig): String {
        val k1 = String.format(Locale.US, "%.4f", config.curvatureK1)
        val k2 = String.format(Locale.US, "%.4f", config.curvatureK2)
        val ipdNorm = String.format(Locale.US, "%.4f", (config.ipdMm - 63.0f) / 160.0f)
        val ca = if (config.chromaticAberrationFix) "0.008" else "0.000"
        return """
            #version 300 es
            precision highp float;

            uniform sampler2D uSourceFrame;
            in vec2 vTexCoord;
            out vec4 fragColor;

            const float K1 = $k1;
            const float K2 = $k2;
            const float IPD_SHIFT = $ipdNorm;
            const float CA_OFFSET = $ca;

            vec2 distortLens(vec2 p, float scale) {
                float r2 = dot(p, p);
                float factor = 1.0 + (K1 * r2) + (K2 * r2 * r2);
                return p * factor * scale;
            }

            void main() {
                bool isRightEye = vTexCoord.x >= 0.5;
                vec2 eyeUv = vec2(isRightEye ? (vTexCoord.x - 0.5) * 2.0 : vTexCoord.x * 2.0, vTexCoord.y);
                float centerShift = isRightEye ? -IPD_SHIFT : IPD_SHIFT;
                vec2 centered = (eyeUv - vec2(0.5 + centerShift, 0.5)) * 2.0;

                vec2 uvR = distortLens(centered, 1.0 + CA_OFFSET) * 0.5 + 0.5;
                vec2 uvG = distortLens(centered, 1.0) * 0.5 + 0.5;
                vec2 uvB = distortLens(centered, 1.0 - CA_OFFSET) * 0.5 + 0.5;

                if (any(lessThan(uvG, vec2(0.0))) || any(greaterThan(uvG, vec2(1.0)))) {
                    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }

                float r = texture(uSourceFrame, uvR).r;
                float g = texture(uSourceFrame, uvG).g;
                float b = texture(uSourceFrame, uvB).b;
                float vignette = smoothstep(1.08, 0.72, length(centered));
                fragColor = vec4(vec3(r, g, b) * vignette, 1.0);
            }
        """.trimIndent()
    }

    private fun buildConfigSummary(config: VrPatchConfig): String {
        val parts = mutableListOf<String>()
        parts.add(if (config.compatibilityMode == VrCompatibilityMode.HEADSET_NATIVE) "Quest HMD" else "Game-Safe")
        if (config.abiMode != AbiCompatibilityMode.AUTO_ALL_ARM) parts.add(config.abiMode.label)
        if (config.enableOpenXr) parts.add("OpenXR")
        if (config.enableHandTracking) parts.add("Hands")
        if (config.enableGyroscope) parts.add(if (config.gyroDofMode.code.startsWith("6")) "6DoF Gyro" else "3DoF Gyro")
        if (config.enableSplitScreen) {
            parts.add("SBS k1=${String.format(Locale.US, "%.2f", config.curvatureK1)}")
        }
        return parts.joinToString(" • ")
    }
}
