package com.example.patcher

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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
 * AndroidManifest.xml patching, OpenXR & curved SBS shader injection, zipalign (4B/16KB),
 * and v1+v2 signing engine with dedicated Unity, Unreal Engine (UE4/UE5), Godot, and
 * Meta Quest VR game compatibility safeguards.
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
            .removeSuffix(".zip")

        val packageName = pkgInfo?.packageName ?: "unknown.package"
        val versionName = pkgInfo?.versionName ?: "1.0"
        val versionCode = if (pkgInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode
            else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
        } else 1L

        val minSdk = appInfo?.minSdkVersion ?: 24
        val targetSdk = appInfo?.targetSdkVersion ?: 34

        val abis = linkedSetOf<String>()
        var hasOpenXrLoader = false
        var hasOculusNative = false
        var hasUnityLib = false
        var hasUnityData = false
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
                        if (parts.size >= 3) abis.add(parts[1])
                        if (lower.contains("openxr")) hasOpenXrLoader = true
                        if (lower.contains("ovrplugin") || lower.contains("vrapi") || lower.contains("oculus")) {
                            hasOculusNative = true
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
        val isUnity = hasUnityLib || hasUnityData || (info?.hasUnityActivity == true)
        val isUnreal = hasUnreal5 || hasUnreal4 || hasUnrealPak || (info?.hasUnrealActivity == true)
        val isMetaQuestVr = hasOculusNative || hasOpenXrLoader || (info?.hasMetaQuestManifest == true)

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

        // Detect missing native splits (most common reason Unity/Unreal games crash immediately after launch!)
        val missingNativeSplits = !prepared.isSplitBundle && (
            ((isUnity && !hasUnityLib) || (isUnreal && !hasUnreal4 && !hasUnreal5)) ||
                ((info?.isSplitRequired == true || info?.hasSplitsMeta == true) && abis.isEmpty())
            )

        val diagnostics = buildDiagnostics(
            isUnity = isUnity,
            isUnreal = isUnreal,
            isMetaQuestVr = isMetaQuestVr,
            hasOpenXrLoader = hasOpenXrLoader,
            hasOculusNative = hasOculusNative,
            prepared = prepared,
            missingNativeSplits = missingNativeSplits,
            hasPairIp = hasPairIp,
            abis = abis.toList(),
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
            nativeAbis = abis.toList(),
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
            diagnostics = diagnostics,
        )
    }

    private fun buildDiagnostics(
        isUnity: Boolean,
        isUnreal: Boolean,
        isMetaQuestVr: Boolean,
        hasOpenXrLoader: Boolean,
        hasOculusNative: Boolean,
        prepared: SplitApkMerger.ExtractedBundle,
        missingNativeSplits: Boolean,
        hasPairIp: Boolean,
        abis: List<String>,
        axmlInfo: BinaryXmlPatcher.InspectInfo?,
    ): List<CompatibilityDiagnostic> {
        val list = mutableListOf<CompatibilityDiagnostic>()

        if (prepared.isSplitBundle) {
            list.add(
                CompatibilityDiagnostic(
                    title = "Split APK bundle ready to merge",
                    detail = "${prepared.summary}. Native libraries & asset packs will be merged into one standalone APK and split flags will be stripped.",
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

        if (isMetaQuestVr) {
            val fixes = mutableListOf<String>()
            if ((axmlInfo?.strictVrRequirementCount ?: 0) > 0) {
                fixes.add("relaxes ${axmlInfo?.strictVrRequirementCount} strict VR/Quest hardware requirement(s)")
            }
            if (axmlInfo?.missingPhoneLauncherCategory == true) {
                fixes.add("adds a phone launcher icon")
            }
            if (axmlInfo?.hasVrOnlyModeMeta == true) {
                fixes.add("softens vr_only -> dual")
            }
            val fixText = if (fixes.isNotEmpty()) {
                "Game-Safe mode automatically ${fixes.joinToString(", ")}."
            } else {
                "Native OpenXR/Oculus libraries detected (${if (hasOpenXrLoader) "OpenXR" else if (hasOculusNative) "Oculus VR" else "VR manifest"})."
            }
            list.add(
                CompatibilityDiagnostic(
                    title = "Meta Quest / OpenXR VR package detected",
                    detail = fixText,
                    severity = WarningSeverity.INFO,
                )
            )
        } else if (isUnity || isUnreal) {
            val engineName = if (isUnity) "Unity" else "Unreal Engine"
            list.add(
                CompatibilityDiagnostic(
                    title = "$engineName crash protection active",
                    detail = "Game-Safe mode preserves uncompressed game packs & 16KB-aligned native .so libraries, skips GearVR vr_only flags, and disables blocking startup permission dialogs.",
                    severity = WarningSeverity.INFO,
                )
            )
        }

        if (prepared.hasEmbeddedObb) {
            list.add(
                CompatibilityDiagnostic(
                    title = "External OBB data detected",
                    detail = "This bundle includes an .obb data file. Make sure the OBB remains in Android/obb/<package>/ after installing.",
                    severity = WarningSeverity.WARNING,
                )
            )
        }

        if (abis.isNotEmpty()) {
            val deviceAbis = try {
                Build.SUPPORTED_ABIS?.toList().orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            if (deviceAbis.isNotEmpty() && abis.none { it in deviceAbis }) {
                list.add(
                    CompatibilityDiagnostic(
                        title = "CPU architecture mismatch",
                        detail = "APK only contains ${abis.joinToString(", ")}, while this device supports ${deviceAbis.joinToString(", ")}.",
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
                detail = "Indexing entries & preserving 16KB native library alignment",
                status = StepStatus.RUNNING,
            ),
            PatchStepLog("manifest", "Patch Binary AndroidManifest.xml", "Applying engine-safe OpenXR permissions, features & VR metadata", StepStatus.PENDING),
            PatchStepLog("assets", "Inject VR Optics & GLSL Shaders", "Writing barrel curvature shader & OpenXR bridge profile", StepStatus.PENDING),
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

            val entrySources = mutableListOf<ApkSigner.ApkEntrySource>()
            val seenNames = HashSet<String>()
            var originalManifestBytes: ByteArray? = null

            // Force .so libraries to STORED + 16KB alignment when extractNativeLibs != true or split-merged
            val forceStoreNativeLibs = inspectResult.extractNativeLibs != true || inspectResult.isSplitBundle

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

                    // Skip duplicate resources.arsc / stamp files from secondary splits
                    if (!isBase && name == "resources.arsc") continue
                    if (!seenNames.add(name)) continue

                    val lower = name.lowercase(Locale.US)
                    val isNativeSo = lower.startsWith("lib/") && lower.endsWith(".so")
                    val isGameNoCompress = noCompressGameExtensions.any { lower.endsWith(it) }
                    val shouldStore = e.method == ZipEntry.STORED ||
                        name == "resources.arsc" ||
                        (isNativeSo && forceStoreNativeLibs) ||
                        (isGameNoCompress && (e.method == ZipEntry.STORED || !isBase))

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

            val mergeNote = if (extraSplitZips.isNotEmpty()) {
                "merged ${1 + extraSplitZips.size} splits, "
            } else {
                ""
            }
            steps[0] = steps[0].copy(
                status = StepStatus.SUCCESS,
                detail = "Indexed ${entrySources.size + 1} entries (${mergeNote}streaming mode)",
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

            // Put patched AndroidManifest.xml first in the APK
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

            entrySources.add(
                ApkSigner.ApkEntrySource.Memory(
                    name = vrProfileAsset,
                    bytes = buildVrProfileJson(inspectResult, config).toByteArray(StandardCharsets.UTF_8),
                    stored = false,
                )
            )
            injectedAssetPaths.add(vrProfileAsset)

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

            steps[2] = steps[2].copy(
                status = StepStatus.SUCCESS,
                detail = "Prepared ${injectedAssetPaths.size} OpenXR & curved SBS shader assets",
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
        // Strip Google Play SourceStamp marker when re-signing to avoid stamp mismatch errors
        if (upper == "STAMP-CERT-SHA256") return true
        if (!upper.startsWith("META-INF/")) return false
        return upper == "META-INF/MANIFEST.MF" ||
            upper.endsWith(".SF") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".EC") ||
            upper.startsWith("META-INF/SIG-")
    }

    private fun buildManifestPatchRequest(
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

            // Only inject Oculus/GearVR headset flags in Headset Native mode so standard
            // Unity / Unreal / Godot games without libovrplugin.so never abort on launch!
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
            perms.add("com.oculus.permission.HAND_TRACKING")
            perms.add("android.permission.CAMERA")
            features.add("oculus.software.handtracking")
            features.add("android.hardware.camera")
            if (isHeadsetNative) {
                meta.add("com.oculus.handtracking.frequency" to config.handTrackingMode.metaValue)
                meta.add("com.oculus.handtracking.version" to "V2.0")
            }
            meta.add("openxr.patcher.hand_frequency" to config.handTrackingMode.metaValue)
            boolMeta.add("openxr.patcher.hand_pinch_click" to config.pinchToClick)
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

        // Prevent UnityPlayer from blocking/crashing at boot while auto-requesting added permissions
        if (inspectResult.isUnityGame) {
            boolMeta.add("unityplayer.SkipPermissionsDialog" to true)
        }

        return BinaryXmlPatcher.PatchRequest(
            permissions = perms,
            optionalFeatures = features,
            metaData = meta,
            booleanMetaData = boolMeta,
            stripSplitFlags = inspectResult.isSplitBundle,
            // Always relax strict VR/Oculus required="true" features & libraries so Meta VR games install cleanly
            relaxVrRequirements = true,
            // In Game-Safe mode, ensure Meta Quest VR-only apps get a phone LAUNCHER icon and soften vr_only -> dual
            ensureLauncherCategory = !isHeadsetNative,
            softenVrOnlyMode = !isHeadsetNative,
        )
    }

    private fun buildVrProfileJson(inspect: ApkInspectResult, config: VrPatchConfig): String {
        val root = JSONObject().apply {
            put("schema", "xr_patcher.openxr.v2")
            put("targetPackage", inspect.packageName)
            put("targetVersion", inspect.versionName)
            put("detectedEngine", inspect.detectedEngine)
            put("compatibilityMode", config.compatibilityMode.name)
            put("openxr", JSONObject().apply {
                put("enabled", config.enableOpenXr)
                put("forceVrOnlyMode", config.compatibilityMode == VrCompatibilityMode.HEADSET_NATIVE && config.forceVrOnlyMode)
                put("emulateHmdRuntime", true)
            })
            put("handTracking", JSONObject().apply {
                put("enabled", config.enableHandTracking)
                put("frequency", config.handTrackingMode.metaValue)
                put("pinchToClick", config.pinchToClick)
                put("extension", "XR_EXT_hand_tracking")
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

    private fun buildOpenXrLayerJson(config: VrPatchConfig): String {
        val root = JSONObject().apply {
            put("file_format_version", "1.0.0")
            put("api_layer", JSONObject().apply {
                put("name", "XR_APILAYER_XRPATCHER_mobile_vr_bridge")
                put("api_version", "1.0")
                put("implementation_version", "2")
                put("description", "Universal OpenXR sensor, optical hand tracking & curved SBS stereo layer")
                put("compatibility_mode", config.compatibilityMode.name)
                put("enable_hand_tracking", config.enableHandTracking)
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
        if (config.enableOpenXr) parts.add("OpenXR")
        if (config.enableHandTracking) parts.add("Hands")
        if (config.enableGyroscope) parts.add(if (config.gyroDofMode.code.startsWith("6")) "6DoF Gyro" else "3DoF Gyro")
        if (config.enableSplitScreen) {
            parts.add("SBS k1=${String.format(Locale.US, "%.2f", config.curvatureK1)}")
        }
        return parts.joinToString(" • ")
    }
}
