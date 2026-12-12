package com.example.patcher

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.example.model.ApkInspectResult
import com.example.model.ManifestPatchDiff
import com.example.model.PatchStepLog
import com.example.model.PatchedApkRecord
import com.example.model.StepStatus
import com.example.model.VrPatchConfig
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
 * End-to-end Android APK inspection, binary AndroidManifest.xml patching,
 * OpenXR / curved split-screen shader asset injection, zipalign, and v1+v2 signing engine.
 */
class ApkPatcherEngine(private val context: Context) {

    private val keystoreDir: File get() = File(context.filesDir, "keystore")
    private val patchedDir: File get() = File(context.filesDir, "patched_apks").apply { mkdirs() }

    suspend fun inspectApk(apkFile: File, displayFileName: String): ApkInspectResult = withContext(Dispatchers.IO) {
        require(apkFile.exists() && apkFile.length() > 0) { "APK file does not exist or is empty." }

        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        }

        val appInfo = pkgInfo?.applicationInfo?.apply {
            sourceDir = apkFile.absolutePath
            publicSourceDir = apkFile.absolutePath
        }

        val appLabel = try {
            appInfo?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } ?: displayFileName.removeSuffix(".apk")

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
        var hasUnity = false
        var hasUnreal = false
        var hasGodot = false
        var dexCount = 0
        var entryCount = 0
        var manifestPermissions = pkgInfo?.requestedPermissions?.toList().orEmpty()
        var hasExistingVrMeta = false

        ZipFile(apkFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                entryCount++
                val n = e.name
                if (n.startsWith("lib/") && n.endsWith(".so")) {
                    val parts = n.split("/")
                    if (parts.size >= 3) abis.add(parts[1])
                    if (n.contains("openxr", ignoreCase = true)) hasOpenXrLoader = true
                    if (n.contains("libunity.so", ignoreCase = true)) hasUnity = true
                    if (n.contains("libUE4.so", ignoreCase = true) || n.contains("libUnreal.so", ignoreCase = true)) hasUnreal = true
                    if (n.contains("libgodot", ignoreCase = true)) hasGodot = true
                } else if (n.startsWith("classes") && n.endsWith(".dex")) {
                    dexCount++
                } else if (n == "AndroidManifest.xml") {
                    try {
                        val bytes = zip.getInputStream(e).readBytes()
                        val axmlInfo = BinaryXmlPatcher.inspect(bytes)
                        if (manifestPermissions.isEmpty()) {
                            manifestPermissions = axmlInfo.permissions.toList()
                        }
                        hasExistingVrMeta = axmlInfo.metaDataNames.any {
                            it.contains("vr", ignoreCase = true) ||
                                it.contains("openxr", ignoreCase = true) ||
                                it.contains("oculus", ignoreCase = true)
                        } || axmlInfo.features.any { it.contains("vr", ignoreCase = true) }
                    } catch (_: Exception) {
                        // Ignore inspect fallback if manifest is non-standard
                    }
                }
            }
        }

        val engine = when {
            hasUnity -> "Unity Engine"
            hasUnreal -> "Unreal Engine"
            hasGodot -> "Godot Engine"
            abis.isNotEmpty() -> "Native / C++ (${abis.first()})"
            else -> "Android JVM / Compose"
        }

        ApkInspectResult(
            sourcePath = apkFile.absolutePath,
            fileName = displayFileName,
            appLabel = appLabel,
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            sizeBytes = apkFile.length(),
            minSdk = minSdk,
            targetSdk = targetSdk,
            nativeAbis = abis.toList(),
            detectedEngine = engine,
            existingPermissions = manifestPermissions.distinct().sorted(),
            hasOpenXrLoader = hasOpenXrLoader,
            hasExistingVrMeta = hasExistingVrMeta,
            dexCount = dexCount,
            entryCount = entryCount,
            hasV2SignatureBlock = ApkSigner.hasApkSignatureSchemeV2Block(apkFile),
        )
    }

    suspend fun patchAndSignApk(
        inspectResult: ApkInspectResult,
        config: VrPatchConfig,
        onStepUpdate: (List<PatchStepLog>) -> Unit,
    ): PatchedApkRecord = withContext(Dispatchers.IO) {
        val steps = mutableListOf(
            PatchStepLog("extract", "Read APK Archive", "Opening source entries & preserving native alignment", StepStatus.RUNNING),
            PatchStepLog("manifest", "Patch Binary AndroidManifest.xml", "Injecting OpenXR permissions, features & VR metadata", StepStatus.PENDING),
            PatchStepLog("assets", "Inject VR Optics & GLSL Shaders", "Writing barrel curvature shader & OpenXR bridge config", StepStatus.PENDING),
            PatchStepLog("sign", "Zipalign & Sign (APK v1 + v2)", "RSA-2048 X.509 signing block & 4-byte / 4KB alignment", StepStatus.PENDING),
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

        ZipFile(sourceApk).use { zip ->
            val entrySources = mutableListOf<ApkSigner.ApkEntrySource>()
            val seenNames = HashSet<String>()
            var originalManifestBytes: ByteArray? = null

            val enumEntries = zip.entries()
            while (enumEntries.hasMoreElements()) {
                val e = enumEntries.nextElement()
                if (e.isDirectory) continue
                val name = e.name
                if (name.endsWith("/")) continue
                if (isSignatureEntry(name)) continue
                if (name.startsWith("assets/openxr_patch/")) continue
                if (!seenNames.add(name)) continue

                if (name == "AndroidManifest.xml") {
                    originalManifestBytes = zip.getInputStream(e).use { it.readBytes() }
                    continue
                }

                // Only store descriptor — bytes are streamed in 64KB chunks during signing (zero OOM!)
                val shouldStore = e.method == ZipEntry.STORED || name == "resources.arsc"
                entrySources.add(
                    ApkSigner.ApkEntrySource.FromZip(
                        name = name,
                        zipEntry = e,
                        stored = shouldStore,
                        alignment = if (name.endsWith(".so")) 16384 else 4,
                    )
                )
            }

            val manifestBytes = originalManifestBytes
                ?: error("AndroidManifest.xml was not found inside the imported APK.")

            steps[0] = steps[0].copy(
                status = StepStatus.SUCCESS,
                detail = "Indexed ${entrySources.size + 1} archive entries (streaming mode)",
            )
            steps[1] = steps[1].copy(status = StepStatus.RUNNING)
            emit()

            // Step 2: Patch binary AndroidManifest.xml
            val patchReq = buildManifestPatchRequest(config)
            val manifestOut = try {
                BinaryXmlPatcher.patch(manifestBytes, patchReq).also {
                    manifestModified = true
                }
            } catch (ex: Exception) {
                throw IllegalStateException("Binary AndroidManifest.xml patching failed: ${ex.message}", ex)
            }
            patchedManifest = manifestOut

            steps[1] = steps[1].copy(
                status = StepStatus.SUCCESS,
                detail = "Added ${manifestOut.addedPermissions.size} perms, " +
                    "${manifestOut.addedFeatures.size} features, " +
                    "${manifestOut.addedMetaData.size} VR meta-data tags",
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
                sourceZip = zip,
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
        if (!name.startsWith("META-INF/")) return false
        val upper = name.uppercase(Locale.US)
        return upper == "META-INF/MANIFEST.MF" ||
            upper.endsWith(".SF") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".EC") ||
            upper.startsWith("META-INF/SIG-")
    }

    private fun buildManifestPatchRequest(config: VrPatchConfig): BinaryXmlPatcher.PatchRequest {
        val perms = mutableListOf<String>()
        val features = mutableListOf<String>()
        val meta = mutableListOf<Pair<String, String>>()

        if (config.enableOpenXr) {
            perms.add("org.khronos.openxr.permission.OPENXR")
            perms.add("org.khronos.openxr.permission.OPENXR_SYSTEM")
            features.add("android.hardware.vr.headtracking")
            meta.add("com.oculus.supportedDevices" to "all")
            meta.add("com.oculus.vr.focusaware" to "true")
            meta.add("openxr.patcher.enabled" to "true")
            if (config.forceVrOnlyMode) {
                meta.add("com.samsung.android.vr.application.mode" to "vr_only")
            }
        }

        if (config.enableHandTracking) {
            perms.add("com.oculus.permission.HAND_TRACKING")
            perms.add("android.permission.CAMERA")
            features.add("oculus.software.handtracking")
            features.add("android.hardware.camera")
            meta.add("com.oculus.handtracking.frequency" to config.handTrackingMode.metaValue)
            meta.add("com.oculus.handtracking.version" to "V2.0")
            meta.add("openxr.patcher.hand_pinch_click" to config.pinchToClick.toString())
        }

        if (config.enableGyroscope) {
            perms.add("android.permission.HIGH_SAMPLING_RATE_SENSORS")
            features.add("android.hardware.sensor.gyroscope")
            features.add("android.hardware.sensor.accelerometer")
            meta.add("openxr.patcher.gyro_mode" to config.gyroDofMode.code)
            meta.add("openxr.patcher.gyro_sensitivity" to String.format(Locale.US, "%.2f", config.gyroSensitivity))
            meta.add("openxr.patcher.drift_correction" to config.driftCorrection.toString())
        }

        if (config.enableSplitScreen) {
            meta.add("openxr.patcher.stereo_mode" to "side_by_side_curved")
            meta.add("openxr.patcher.curvature_k1" to String.format(Locale.US, "%.3f", config.curvatureK1))
            meta.add("openxr.patcher.curvature_k2" to String.format(Locale.US, "%.3f", config.curvatureK2))
            meta.add("openxr.patcher.ipd_mm" to String.format(Locale.US, "%.1f", config.ipdMm))
            meta.add("openxr.patcher.fov_deg" to String.format(Locale.US, "%.0f", config.fovDegrees))
            meta.add("openxr.patcher.chromatic_fix" to config.chromaticAberrationFix.toString())
        }

        return BinaryXmlPatcher.PatchRequest(
            permissions = perms,
            optionalFeatures = features,
            metaData = meta,
        )
    }

    private fun buildVrProfileJson(inspect: ApkInspectResult, config: VrPatchConfig): String {
        val root = JSONObject().apply {
            put("schema", "xr_patcher.openxr.v1")
            put("targetPackage", inspect.packageName)
            put("targetVersion", inspect.versionName)
            put("openxr", JSONObject().apply {
                put("enabled", config.enableOpenXr)
                put("forceVrOnlyMode", config.forceVrOnlyMode)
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
                put("implementation_version", "1")
                put("description", "Mobile OpenXR sensor, optical hand tracking & curved SBS stereo layer")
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
        if (config.enableOpenXr) parts.add("OpenXR")
        if (config.enableHandTracking) parts.add("Hands")
        if (config.enableGyroscope) parts.add(if (config.gyroDofMode.code.startsWith("6")) "6DoF Gyro" else "3DoF Gyro")
        if (config.enableSplitScreen) {
            parts.add("SBS k1=${String.format(Locale.US, "%.2f", config.curvatureK1)}")
        }
        return parts.joinToString(" • ")
    }
}
