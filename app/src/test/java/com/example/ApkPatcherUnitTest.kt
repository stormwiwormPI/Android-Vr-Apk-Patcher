package com.example

import com.example.model.AbiCompatibilityMode
import com.example.model.ApkInspectResult
import com.example.model.VrPatchConfig
import com.example.patcher.ApkPatcherEngine
import com.example.patcher.ApkSigner
import com.example.patcher.BinaryXmlPatcher
import com.example.patcher.ElfSonamePatcher
import com.example.patcher.SplitApkMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ApkPatcherUnitTest {

    @Test
    fun binaryXmlPatcher_injectsOpenXrPermissionsFeaturesAndBooleanMetaCleanly() {
        val sampleAxml = buildMinimalBinaryManifest()
        val before = BinaryXmlPatcher.inspect(sampleAxml)
        assertTrue(before.permissions.isEmpty())

        val req = BinaryXmlPatcher.PatchRequest(
            permissions = listOf(
                "org.khronos.openxr.permission.OPENXR",
                "com.oculus.permission.HAND_TRACKING",
                "android.permission.HIGH_SAMPLING_RATE_SENSORS",
            ),
            optionalFeatures = listOf(
                "android.hardware.vr.headtracking",
                "oculus.software.handtracking",
                "android.hardware.sensor.gyroscope",
            ),
            metaData = listOf(
                "openxr.patcher.curvature_k1" to "0.240",
            ),
            booleanMetaData = listOf(
                "unityplayer.SkipPermissionsDialog" to true,
                "openxr.patcher.enabled" to true,
            ),
        )

        val result = BinaryXmlPatcher.patch(sampleAxml, req)
        assertEquals(3, result.addedPermissions.size)
        assertEquals(3, result.addedFeatures.size)
        assertEquals(3, result.addedMetaData.size)

        val after = BinaryXmlPatcher.inspect(result.patchedBytes)
        assertTrue("org.khronos.openxr.permission.OPENXR" in after.permissions)
        assertTrue("android.hardware.vr.headtracking" in after.features)
        assertTrue("openxr.patcher.curvature_k1" in after.metaDataNames)
        assertTrue("unityplayer.SkipPermissionsDialog" in after.metaDataNames)
        assertTrue(after.hasUnityActivity)

        // Idempotency check: re-patching same request adds 0 duplicates
        val secondPass = BinaryXmlPatcher.patch(result.patchedBytes, req)
        assertTrue(secondPass.addedPermissions.isEmpty())
        assertTrue(secondPass.addedFeatures.isEmpty())
        assertTrue(secondPass.addedMetaData.isEmpty())
    }

    @Test
    fun binaryXmlPatcher_relaxesMetaQuestRequirementsAddsLauncherAndStripsSplitFlags() {
        val questSplitAxml = buildMetaQuestSplitBinaryManifest()
        val before = BinaryXmlPatcher.inspect(questSplitAxml)
        assertTrue("Should detect Meta Quest manifest", before.hasMetaQuestManifest)
        assertTrue("Should detect split required flag", before.isSplitRequired)
        assertTrue("Should detect splits meta-data", before.hasSplitsMeta)
        assertEquals("Should detect 1 strict VR uses-library requirement (keeping uses-feature headtracking intact)", 1, before.strictVrRequirementCount)
        assertTrue("Should detect vr_only mode", before.hasVrOnlyModeMeta)
        assertTrue("Should detect missing phone LAUNCHER category", before.missingPhoneLauncherCategory)

        val result = BinaryXmlPatcher.patch(
            questSplitAxml,
            BinaryXmlPatcher.PatchRequest(
                permissions = listOf("org.khronos.openxr.permission.OPENXR"),
                optionalFeatures = listOf("android.hardware.sensor.gyroscope"),
                metaData = listOf("openxr.patcher.compat_mode" to "safe_universal"),
                booleanMetaData = listOf("unityplayer.SkipPermissionsDialog" to true),
                stripSplitFlags = true,
                relaxVrRequirements = true,
                ensureLauncherCategory = true,
                softenVrOnlyMode = true,
            ),
        )

        assertTrue(result.strippedSplitFlags)
        assertEquals(1, result.relaxedVrRequirementCount)
        assertTrue(result.addedLauncherCategory)
        assertTrue(result.softenedVrOnlyMode)

        val after = BinaryXmlPatcher.inspect(result.patchedBytes)
        assertFalse("isSplitRequired should be cleared", after.isSplitRequired)
        assertFalse("com.android.vending.splits.required should be stripped", after.hasSplitsMeta)
        assertEquals("Strict VR uses-library requirements should now be 0", 0, after.strictVrRequirementCount)
        assertFalse("vr_only should be softened to dual", after.hasVrOnlyModeMeta)
        assertFalse("LAUNCHER category should now exist", after.missingPhoneLauncherCategory)
    }

    @Test
    fun binaryXmlPatcher_flipsExtractNativeLibsFalseToTrueForUnityAndArmv7() {
        val manifestWithFalseExtract = buildExtractNativeLibsFalseManifest()
        val result = BinaryXmlPatcher.patch(
            manifestWithFalseExtract,
            BinaryXmlPatcher.PatchRequest(
                permissions = listOf("org.khronos.openxr.permission.OPENXR"),
                optionalFeatures = emptyList(),
                metaData = emptyList(),
                booleanMetaData = listOf("openxr.patcher.dual_hand_controllers" to true),
                forceExtractNativeLibs = true,
            ),
        )
        assertTrue("extractNativeLibs should have been flipped from false to true", result.forcedExtractNativeLibs)

        // Second pass should not need to flip again (already true)
        val second = BinaryXmlPatcher.patch(
            result.patchedBytes,
            BinaryXmlPatcher.PatchRequest(
                permissions = emptyList(),
                optionalFeatures = emptyList(),
                metaData = emptyList(),
                forceExtractNativeLibs = true,
            ),
        )
        assertFalse("Second pass should see extractNativeLibs already true", second.forcedExtractNativeLibs)
    }

    @Test
    fun binaryXmlPatcher_injectsOpenXrBrokerQueriesAndBumpsLegacy32BitTargetSdk() {
        val legacyManifest = buildLegacy32BitManifest(targetSdk = 19)
        val before = BinaryXmlPatcher.inspect(legacyManifest)
        assertEquals(19, before.targetSdkVersion)
        assertFalse(before.hasOpenXrBrokerQueries)

        val result = BinaryXmlPatcher.patch(
            legacyManifest,
            BinaryXmlPatcher.PatchRequest(
                permissions = listOf("org.khronos.openxr.permission.OPENXR"),
                optionalFeatures = listOf("android.hardware.vr.headtracking"),
                metaData = emptyList(),
                injectOpenXrBrokerQueries = true,
                minTargetSdkVersion = 24,
            ),
        )
        assertTrue("Should inject OpenXR Runtime Broker <queries>", result.addedOpenXrBrokerQueries)
        assertEquals(19, result.bumpedLegacyTargetSdkFrom)

        val after = BinaryXmlPatcher.inspect(result.patchedBytes)
        assertTrue("Inspect should detect injected OpenXR broker queries", after.hasOpenXrBrokerQueries)
        assertEquals(24, after.targetSdkVersion)

        // Idempotency check
        val second = BinaryXmlPatcher.patch(
            result.patchedBytes,
            BinaryXmlPatcher.PatchRequest(
                permissions = listOf("org.khronos.openxr.permission.OPENXR"),
                optionalFeatures = listOf("android.hardware.vr.headtracking"),
                metaData = emptyList(),
                injectOpenXrBrokerQueries = true,
                minTargetSdkVersion = 24,
            ),
        )
        assertFalse("Second pass should not re-add queries", second.addedOpenXrBrokerQueries)
        assertEquals(null, second.bumpedLegacyTargetSdkFrom)
    }

    @Test
    fun apkPatcherEngine_resolvesArmv7AndPrunesIncompleteMixedAbis() {
        // Classic Unity crash case: full armeabi-v7a engine libs + stray arm64-v8a analytics .so
        val mixedUnityLibs = mapOf(
            "armeabi-v7a" to setOf("libunity.so", "libmain.so", "libil2cpp.so"),
            "arm64-v8a" to setOf("libhelper_only.so"),
        )
        val autoSelection = ApkPatcherEngine.resolveAllowedAbis(mixedUnityLibs, AbiCompatibilityMode.AUTO_ALL_ARM)
        assertEquals(setOf("armeabi-v7a"), autoSelection)

        // When arm64-v8a, armeabi-v7a, and x86_64 are all complete, AUTO_ALL_ARM keeps all of them
        val completeMultiAbi = mapOf(
            "armeabi-v7a" to setOf("libunity.so", "libmain.so", "libil2cpp.so"),
            "arm64-v8a" to setOf("libunity.so", "libmain.so", "libil2cpp.so"),
            "x86_64" to setOf("libunity.so", "libmain.so", "libil2cpp.so"),
        )
        assertEquals(
            setOf("armeabi-v7a", "arm64-v8a", "x86_64"),
            ApkPatcherEngine.resolveAllowedAbis(completeMultiAbi, AbiCompatibilityMode.AUTO_ALL_ARM),
        )
        assertEquals(
            setOf("armeabi-v7a"),
            ApkPatcherEngine.resolveAllowedAbis(completeMultiAbi, AbiCompatibilityMode.FORCE_ARMEABI_V7A),
        )
        assertEquals(
            setOf("arm64-v8a"),
            ApkPatcherEngine.resolveAllowedAbis(completeMultiAbi, AbiCompatibilityMode.PREFER_ARM64),
        )
    }

    @Test
    fun safeUniversalDefaults_doNotInjectHangingPermissionsOrExtractNativeLibs() {
        val defaultConfig = VrPatchConfig()
        assertTrue("embedPhoneOpenXrRuntime must default to true (Hybrid Phone + Quest passthrough)", defaultConfig.embedPhoneOpenXrRuntime)
        assertFalse("forceExtractNativeLibs must default to false", defaultConfig.forceExtractNativeLibs)
        assertFalse("swapToKhronosOpenXrLoader must default to false", defaultConfig.swapToKhronosOpenXrLoader)
        assertFalse("bypassUnityXrBootCrash must default to false", defaultConfig.bypassUnityXrBootCrash)
        assertTrue("injectCameraPermission must default to true for Camera2 optical hand tracking", defaultConfig.injectCameraPermission)

        val unityInspect = ApkInspectResult(
            sourcePath = "/tmp/game.apk",
            fileName = "game.apk",
            appLabel = "Unity Game",
            packageName = "com.example.unitygame",
            versionName = "1.0",
            versionCode = 1L,
            sizeBytes = 10_000_000L,
            minSdk = 24,
            targetSdk = 34,
            nativeAbis = listOf("arm64-v8a", "armeabi-v7a"),
            detectedEngine = "Unity (IL2CPP)",
            existingPermissions = emptyList(),
            hasOpenXrLoader = false,
            hasExistingVrMeta = false,
            dexCount = 2,
            entryCount = 200,
            hasV2SignatureBlock = true,
            isUnityGame = true,
        )

        val req = ApkPatcherEngine.createManifestPatchRequest(unityInspect, defaultConfig)
        assertTrue("Should include CAMERA permission for optical dual-hand controller tracking", "android.permission.CAMERA" in req.permissions)
        assertFalse("Must not inject Oculus 3D hand tracking permission", "com.oculus.permission.HAND_TRACKING" in req.permissions)
        assertFalse("Must not inject Oculus 3D hand tracking feature", "oculus.software.handtracking" in req.optionalFeatures)
        assertFalse("Must not flip extractNativeLibs by default", req.forceExtractNativeLibs)
        assertTrue("Unity games must include SkipPermissionsDialog when CAMERA is injected so boot never blocks", req.booleanMetaData.any { it.first == "unityplayer.SkipPermissionsDialog" && it.second })
        assertFalse("Must not inject OpenXR broker queries by default", req.injectOpenXrBrokerQueries)
        assertFalse("Must not rewrite vr_only to dual", req.softenVrOnlyMode)
        assertFalse("Must not inject LAUNCHER into non-OpenXR apps", req.ensureLauncherCategory)
        assertFalse("Must not relax uses-library on non-VR apps", req.relaxVrRequirements)
        // Hands mapped strictly as 2 controllers (no 3D hand mesh)
        assertTrue(req.booleanMetaData.any { it.first == "openxr.patcher.dual_hand_controllers" && it.second })
        assertTrue(req.booleanMetaData.any { it.first == "openxr.patcher.pinch_is_trigger_click" && it.second })
        assertTrue(req.booleanMetaData.any { it.first == "openxr.patcher.hand_mesh_disabled" && it.second })
        assertTrue(req.metaData.any { it.first == "openxr.patcher.hand_input_mode" && it.second == "controllers_only" })
        assertTrue(req.metaData.any { it.first == "openxr.patcher.left_hand_path" && it.second == "/user/hand/left" })
        assertTrue(req.metaData.any { it.first == "openxr.patcher.right_hand_path" && it.second == "/user/hand/right" })

        // Verify Quest OpenXR APK (like Metulas) enables phone LAUNCHER + relaxes Oculus uses-library
        // while keeping vr_only and headtracking uses-feature intact for Quest!
        val questOpenXrInspect = unityInspect.copy(hasOpenXrLoader = true, hasExistingVrMeta = true, isUnityGame = false)
        val questDefaultReq = ApkPatcherEngine.createManifestPatchRequest(questOpenXrInspect, defaultConfig)
        assertFalse("Default patch on Quest OpenXR APK must NOT soften vr_only -> dual", questDefaultReq.softenVrOnlyMode)
        assertTrue("Default patch on Quest OpenXR APK should ensure phone LAUNCHER category", questDefaultReq.ensureLauncherCategory)
        assertFalse("Default patch on Quest OpenXR APK must NOT inject <queries>", questDefaultReq.injectOpenXrBrokerQueries)
        assertTrue("Default patch on Quest OpenXR APK should relax strict Oculus <uses-library>", questDefaultReq.relaxVrRequirements)

        val questManifestOut = BinaryXmlPatcher.patch(buildMetaQuestSplitBinaryManifest(), questDefaultReq)
        assertFalse("vr_only must remain untouched", questManifestOut.softenedVrOnlyMode)
        assertTrue("LAUNCHER should be injected when missing on Quest OpenXR APK", questManifestOut.addedLauncherCategory)
        assertEquals("Only strict Oculus <uses-library> should be relaxed (not headtracking feature)", 1, questManifestOut.relaxedVrRequirementCount)
        assertFalse("No <queries> should be injected by default", questManifestOut.addedOpenXrBrokerQueries)

        // Even in HEADSET_NATIVE mode, do NOT inject 3D hand mesh / Oculus handtracking flags
        val headsetReq = ApkPatcherEngine.createManifestPatchRequest(
            unityInspect,
            defaultConfig.copy(compatibilityMode = com.example.model.VrCompatibilityMode.HEADSET_NATIVE),
        )
        assertFalse("HEADSET_NATIVE must not inject com.oculus.permission.HAND_TRACKING", "com.oculus.permission.HAND_TRACKING" in headsetReq.permissions)
        assertFalse("HEADSET_NATIVE must not inject oculus.software.handtracking", "oculus.software.handtracking" in headsetReq.optionalFeatures)
        assertFalse("HEADSET_NATIVE must not inject com.oculus.handtracking.version", headsetReq.metaData.any { it.first == "com.oculus.handtracking.version" })
    }

    @Test
    fun apkPatcherEngine_patchesUnityBootConfigAndDetectsQuestXrSubsystems() {
        val originalBootConfig = """
            gfx-enable-gfx-jobs=1
            vr-enabled=1
            xr-boot-settings=oculus-loader
            hdr-display-enabled=0
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val (patchedBytes, changed) = ApkPatcherEngine.patchUnityBootConfig(originalBootConfig)
        assertTrue("boot.config should be modified", changed)
        val patchedText = String(patchedBytes, StandardCharsets.UTF_8)
        assertTrue("vr-enabled should be set to 0", patchedText.contains("vr-enabled=0"))
        assertFalse("xr-boot-settings should be removed", patchedText.contains("xr-boot-settings="))
        assertTrue("unrelated Unity settings should stay intact", patchedText.contains("gfx-enable-gfx-jobs=1"))

        assertTrue(
            ApkPatcherEngine.isQuestXrSubsystemManifest(
                "assets/bin/Data/UnitySubsystems/OculusXRPlugin/UnitySubsystemsManifest.json"
            )
        )
        assertTrue(
            ApkPatcherEngine.isQuestXrSubsystemManifest(
                "assets/bin/Data/UnitySubsystems/UnityOpenXR/UnitySubsystemsManifest.json"
            )
        )
        assertFalse(
            ApkPatcherEngine.isQuestXrSubsystemManifest(
                "assets/bin/Data/UnitySubsystems/CustomAudioSubsystem/UnitySubsystemsManifest.json"
            )
        )
    }

    @Test
    fun splitApkMerger_mergesUnityUnrealBundleAndPassesApksignerAndZipalign() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "xr_split_bundle_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val baseApk = File(tempDir, "base.apk")
            ZipOutputStream(baseApk.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(buildMetaQuestSplitBinaryManifest())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("resources.arsc"))
                zos.write(ByteArray(256) { 0x33 })
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write(ByteArray(128) { 0x11 })
                zos.closeEntry()
                // Long (>72 byte) Unity Addressables path to verify RFC JAR manifest line wrapping!
                zos.putNextEntry(ZipEntry("assets/aa/Android/defaultlocalgroup_assets_all_9f8e7d6c5b4a3210fedcba9876543210.bundle"))
                zos.write(ByteArray(512) { 0x55 })
                zos.closeEntry()
            }

            val arm64Split = File(tempDir, "split_config.arm64_v8a.apk")
            ZipOutputStream(arm64Split.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(buildMinimalBinaryManifest())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("lib/arm64-v8a/libunity.so"))
                zos.write(ByteArray(4096) { 0x7F })
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("lib/arm64-v8a/libUnreal.so"))
                zos.write(ByteArray(4096) { 0x6E })
                zos.closeEntry()
            }

            val assetPackSplit = File(tempDir, "UnityDataAssetPack.apk")
            ZipOutputStream(assetPackSplit.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("assets/MyVRGame/Content/Paks/VRGame-Android_ASTC.pak"))
                zos.write(ByteArray(1024) { 0x2A })
                zos.closeEntry()
            }

            // Package into a single .xapk split bundle
            val bundleFile = File(tempDir, "sample_game.xapk")
            ZipOutputStream(bundleFile.outputStream()).use { zos ->
                listOf(baseApk, arm64Split, assetPackSplit).forEach { part ->
                    zos.putNextEntry(ZipEntry(part.name))
                    zos.write(part.readBytes())
                    zos.closeEntry()
                }
            }

            val prepared = SplitApkMerger.prepareInput(bundleFile, File(tempDir, "work"))
            assertTrue(prepared.isSplitBundle)
            assertEquals(2, prepared.extraSplitApks.size)

            val identity = ApkSigner.loadOrCreateIdentity(File(tempDir, "ks"))
            val outApk = File(tempDir, "merged_game_signed.apk")

            val openZips = mutableListOf<ZipFile>()
            try {
                val baseZip = ZipFile(prepared.baseApk).also { openZips.add(it) }
                val extraZips = prepared.extraSplitApks.map { ZipFile(it).also { z -> openZips.add(z) } }
                val sources = mutableListOf<ApkSigner.ApkEntrySource>()
                val seen = HashSet<String>()

                val origManifest = baseZip.getInputStream(baseZip.getEntry("AndroidManifest.xml")).use { it.readBytes() }
                val patchedManifest = BinaryXmlPatcher.patch(
                    origManifest,
                    BinaryXmlPatcher.PatchRequest(
                        permissions = listOf("org.khronos.openxr.permission.OPENXR"),
                        optionalFeatures = listOf("android.hardware.sensor.gyroscope"),
                        metaData = listOf("openxr.patcher.compat_mode" to "safe_universal"),
                        booleanMetaData = listOf("unityplayer.SkipPermissionsDialog" to true),
                        stripSplitFlags = true,
                        relaxVrRequirements = true,
                        ensureLauncherCategory = true,
                        softenVrOnlyMode = true,
                    ),
                )
                sources.add(ApkSigner.ApkEntrySource.Memory("AndroidManifest.xml", patchedManifest.patchedBytes, stored = false))

                for ((idx, z) in (listOf(baseZip) + extraZips).withIndex()) {
                    val en = z.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        if (e.isDirectory || e.name == "AndroidManifest.xml") continue
                        if (idx > 0 && e.name == "resources.arsc") continue
                        if (!seen.add(e.name)) continue
                        val isSo = e.name.endsWith(".so")
                        val store = isSo || e.name == "resources.arsc" || e.name.endsWith(".pak") || e.name.endsWith(".bundle")
                        sources.add(
                            ApkSigner.ApkEntrySource.FromZip(
                                name = e.name,
                                zipEntry = e,
                                stored = store,
                                alignment = if (isSo) 16384 else 4,
                                zipFile = z,
                            )
                        )
                    }
                }

                ApkSigner.buildAlignedAndSignedApkStreaming(baseZip, sources, outApk, identity)
            } finally {
                openZips.forEach { it.close() }
            }

            assertTrue(outApk.exists())
            assertTrue(ApkSigner.hasApkSignatureSchemeV2Block(outApk))

            ZipFile(outApk).use { z ->
                assertTrue(z.getEntry("lib/arm64-v8a/libunity.so")?.method == ZipEntry.STORED)
                assertTrue(z.getEntry("lib/arm64-v8a/libUnreal.so")?.method == ZipEntry.STORED)
                assertTrue(z.getEntry("assets/MyVRGame/Content/Paks/VRGame-Android_ASTC.pak")?.method == ZipEntry.STORED)
                assertTrue(z.getEntry("assets/aa/Android/defaultlocalgroup_assets_all_9f8e7d6c5b4a3210fedcba9876543210.bundle") != null)
            }

            val sdkRoot = System.getenv("ANDROID_SDK_ROOT")
            if (sdkRoot != null) {
                val buildTools = File(sdkRoot, "build-tools/36.0.0")
                val apksigner = File(buildTools, "apksigner")
                val zipalign = File(buildTools, "zipalign")
                if (apksigner.exists()) {
                    val proc = ProcessBuilder(apksigner.absolutePath, "verify", "-v", "--min-sdk-version", "24", outApk.absolutePath)
                        .redirectErrorStream(true).start()
                    val out = proc.inputStream.bufferedReader().readText()
                    assertEquals("apksigner verify failed:\n$out", 0, proc.waitFor())
                }
                if (zipalign.exists()) {
                    val proc = ProcessBuilder(zipalign.absolutePath, "-c", "-P", "16", "4", outApk.absolutePath)
                        .redirectErrorStream(true).start()
                    val out = proc.inputStream.bufferedReader().readText()
                    assertEquals("zipalign -c -P 16 4 failed:\n$out", 0, proc.waitFor())
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun realDebugApk_streamingPatchAndSignPassesApksignerZipalignAndAapt2() {
        val debugApk = File("build/outputs/apk/debug/app-debug.apk")
        if (!debugApk.exists()) return
        val tempDir = File(System.getProperty("java.io.tmpdir"), "xr_real_stream_${System.nanoTime()}").apply { mkdirs() }
        try {
            val identity = ApkSigner.loadOrCreateIdentity(File(tempDir, "ks"))
            val outApk = File(tempDir, "real_patched_debug.apk")

            ZipFile(debugApk).use { zip ->
                val sources = mutableListOf<ApkSigner.ApkEntrySource>()
                var manifestBytes: ByteArray? = null
                val eEnum = zip.entries()
                while (eEnum.hasMoreElements()) {
                    val e = eEnum.nextElement()
                    if (e.isDirectory || e.name.endsWith("/")) continue
                    if (e.name.startsWith("META-INF/") && (e.name.endsWith(".SF") || e.name.endsWith(".RSA") || e.name.endsWith(".MF"))) continue
                    if (e.name == "AndroidManifest.xml") {
                        manifestBytes = zip.getInputStream(e).use { it.readBytes() }
                        continue
                    }
                    val isSo = e.name.endsWith(".so")
                    val stored = e.method == ZipEntry.STORED || e.name == "resources.arsc" || isSo
                    sources.add(
                        ApkSigner.ApkEntrySource.FromZip(
                            name = e.name,
                            zipEntry = e,
                            stored = stored,
                            alignment = if (isSo) 16384 else 4,
                        )
                    )
                }

                val patched = BinaryXmlPatcher.patch(
                    manifestBytes!!,
                    BinaryXmlPatcher.PatchRequest(
                        permissions = listOf("org.khronos.openxr.permission.OPENXR", "android.permission.HIGH_SAMPLING_RATE_SENSORS"),
                        optionalFeatures = listOf("android.hardware.vr.headtracking", "android.hardware.sensor.gyroscope"),
                        metaData = listOf(
                            "openxr.patcher.curvature_k1" to "0.240",
                            "openxr.patcher.left_hand_path" to "/user/hand/left",
                            "openxr.patcher.right_hand_path" to "/user/hand/right",
                        ),
                        booleanMetaData = listOf(
                            "openxr.patcher.enabled" to true,
                            "openxr.patcher.dual_hand_controllers" to true,
                            "openxr.patcher.pinch_is_trigger_click" to true,
                        ),
                        relaxVrRequirements = true,
                        forceExtractNativeLibs = false,
                        injectOpenXrBrokerQueries = true,
                        minTargetSdkVersion = 24,
                    ),
                )
                sources.add(0, ApkSigner.ApkEntrySource.Memory("AndroidManifest.xml", patched.patchedBytes, stored = false))
                sources.add(ApkSigner.ApkEntrySource.Memory("assets/openxr_patch/vr_profile.json", """{"ok":true}""".toByteArray(), stored = false))

                // Verify app-debug.apk actually bundles both official Khronos OpenXR 1.1 loaders
                assertTrue(
                    "app-debug.apk must bundle arm64-v8a Khronos libopenxr_loader.so",
                    zip.getEntry("assets/openxr_loaders/arm64-v8a/libopenxr_loader.so") != null,
                )
                assertTrue(
                    "app-debug.apk must bundle armeabi-v7a Khronos libopenxr_loader.so",
                    zip.getEntry("assets/openxr_loaders/armeabi-v7a/libopenxr_loader.so") != null,
                )

                var progressCalls = 0
                ApkSigner.buildAlignedAndSignedApkStreaming(
                    sourceZip = zip,
                    entries = sources,
                    outputApk = outApk,
                    identity = identity,
                    onProgress = { _, _ -> progressCalls++ },
                )
                assertTrue(progressCalls > 0)
            }

            assertTrue(outApk.exists())
            assertTrue(ApkSigner.hasApkSignatureSchemeV2Block(outApk))

            val sdkRoot = System.getenv("ANDROID_SDK_ROOT")
            if (sdkRoot != null) {
                val buildTools = File(sdkRoot, "build-tools/36.0.0")
                val apksigner = File(buildTools, "apksigner")
                val zipalign = File(buildTools, "zipalign")
                val aapt2 = File(buildTools, "aapt2")
                if (apksigner.exists()) {
                    val proc = ProcessBuilder(apksigner.absolutePath, "verify", outApk.absolutePath).start()
                    assertEquals("apksigner verify failed", 0, proc.waitFor())
                }
                if (zipalign.exists()) {
                    val proc = ProcessBuilder(zipalign.absolutePath, "-c", "-P", "16", "4", outApk.absolutePath).start()
                    assertEquals("zipalign -c -P 16 4 failed", 0, proc.waitFor())
                }
                if (aapt2.exists()) {
                    val badgingProc = ProcessBuilder(aapt2.absolutePath, "dump", "badging", outApk.absolutePath)
                        .redirectErrorStream(true).start()
                    val badgingOut = badgingProc.inputStream.bufferedReader().readText()
                    assertEquals("aapt2 dump badging failed:\n$badgingOut", 0, badgingProc.waitFor())

                    val treeProc = ProcessBuilder(
                        aapt2.absolutePath, "dump", "xmltree", "--file", "AndroidManifest.xml", outApk.absolutePath
                    ).redirectErrorStream(true).start()
                    val treeOut = treeProc.inputStream.bufferedReader().readText()
                    assertEquals("aapt2 dump xmltree failed:\n$treeOut", 0, treeProc.waitFor())
                    assertTrue("xmltree missing dual_hand_controllers:\n$treeOut", treeOut.contains("openxr.patcher.dual_hand_controllers"))
                    assertTrue("xmltree missing pinch_is_trigger_click:\n$treeOut", treeOut.contains("openxr.patcher.pinch_is_trigger_click"))
                    assertTrue("xmltree missing /user/hand/left:\n$treeOut", treeOut.contains("/user/hand/left"))
                    assertTrue("xmltree missing /user/hand/right:\n$treeOut", treeOut.contains("/user/hand/right"))
                    assertFalse("xmltree reported error:\n$treeOut", treeOut.contains("error:", ignoreCase = true))
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun elfSonamePatcher_patchesArm64AndArmv7OpenXrLoadersInPlace() {
        val sdkRoot = System.getenv("ANDROID_SDK_ROOT")
        val readelf = sdkRoot?.let {
            File(it, "ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf")
        }
        val tempDir = File(System.getProperty("java.io.tmpdir"), "elf_soname_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) {
                val src = File("src/main/assets/phone_openxr_runtime/$abi/libopenxr_loader.so")
                assertTrue("Bundled hybrid runtime missing for $abi", src.exists())
                val orig = src.readBytes()
                if (readelf != null && readelf.exists()) {
                    val origProc = ProcessBuilder(readelf.absolutePath, "-d", src.absolutePath)
                        .redirectErrorStream(true).start()
                    val origOut = origProc.inputStream.bufferedReader().readText()
                    assertEquals("llvm-readelf failed for $abi:\n$origOut", 0, origProc.waitFor())
                    assertFalse(
                        "Hybrid libopenxr_loader.so ($abi) MUST statically link STL (found libc++_shared.so in DT_NEEDED, which crashes apps without libc++_shared.so):\n$origOut",
                        origOut.contains("libc++_shared.so"),
                    )
                }
                val (patched, didPatch) = ElfSonamePatcher.patchSonameInPlace(
                    elfBytes = orig,
                    oldSoname = "libopenxr_loader.so",
                    newSoname = "libopenxr_orignl.so",
                )
                assertTrue("DT_SONAME should be patched for $abi", didPatch)
                assertEquals("Byte length must remain identical for $abi", orig.size, patched.size)
                if (readelf != null && readelf.exists()) {
                    val outFile = File(tempDir, "${abi}_orignl.so").apply { writeBytes(patched) }
                    val proc = ProcessBuilder(readelf.absolutePath, "-d", outFile.absolutePath)
                        .redirectErrorStream(true).start()
                    val out = proc.inputStream.bufferedReader().readText()
                    assertEquals("llvm-readelf failed for $abi:\n$out", 0, proc.waitFor())
                    assertTrue("SONAME not updated in $abi:\n$out", out.contains("[libopenxr_orignl.so]"))
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun realMetulasApk_fullStreamingPatchAndVerifyIfPresent() {
        val metulas = File("/tmp/Metulas.1.apk")
        if (!metulas.exists()) return

        val hybridArm64 = File("src/main/assets/phone_openxr_runtime/arm64-v8a/libopenxr_loader.so")
        val bridgeDex = File("src/main/assets/phone_openxr_runtime/xr_bridge.dex")
        assertTrue("Hybrid arm64 libopenxr_loader.so must exist", hybridArm64.exists())
        assertTrue("PhoneXrOverlay xr_bridge.dex must exist", bridgeDex.exists())

        val tempDir = File(System.getProperty("java.io.tmpdir"), "metulas_e2e_${System.nanoTime()}").apply { mkdirs() }
        try {
            val identity = ApkSigner.loadOrCreateIdentity(File(tempDir, "ks"))
            val outApk = File(tempDir, "metulas_patched.apk")

            ZipFile(metulas).use { zip ->
                val sources = mutableListOf<ApkSigner.ApkEntrySource>()
                var origManifestBytes: ByteArray? = null
                var origLoaderPatched: ByteArray? = null
                var maxDex = 1

                val en = zip.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    if (e.isDirectory || e.name.endsWith("/")) continue
                    val upper = e.name.uppercase()
                    if (upper.startsWith("META-INF/") && (upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".MF"))) continue

                    ApkPatcherEngine.parseDexIndex(e.name)?.let { if (it > maxDex) maxDex = it }

                    if (e.name == "AndroidManifest.xml") {
                        origManifestBytes = zip.getInputStream(e).use { it.readBytes() }
                        continue
                    }
                    if (e.name == "lib/arm64-v8a/libopenxr_loader.so") {
                        val raw = zip.getInputStream(e).use { it.readBytes() }
                        val (patched, ok) = ElfSonamePatcher.patchSonameInPlace(raw, "libopenxr_loader.so", "libopenxr_orignl.so")
                        assertTrue("Metulas libopenxr_loader.so DT_SONAME patch must succeed", ok)
                        origLoaderPatched = patched
                        continue
                    }

                    val isSo = e.name.endsWith(".so")
                    val stored = e.method == ZipEntry.STORED || e.name == "resources.arsc" || isSo
                    sources.add(
                        ApkSigner.ApkEntrySource.FromZip(
                            name = e.name,
                            zipEntry = e,
                            stored = stored,
                            alignment = if (isSo) 16384 else 4,
                            zipFile = zip,
                        )
                    )
                }

                val inspected = BinaryXmlPatcher.inspect(origManifestBytes!!)
                val inspectResult = ApkInspectResult(
                    sourcePath = metulas.absolutePath,
                    fileName = "Metulas.1.apk",
                    appLabel = "Metulas",
                    packageName = "com.v40port.shell",
                    versionName = "44.0-port",
                    versionCode = 2L,
                    sizeBytes = metulas.length(),
                    minSdk = 29,
                    targetSdk = 32,
                    nativeAbis = listOf("arm64-v8a"),
                    detectedEngine = "Native / C++ • Meta/OpenXR",
                    existingPermissions = inspected.permissions.toList(),
                    hasOpenXrLoader = true,
                    hasExistingVrMeta = true,
                    dexCount = 1,
                    entryCount = 236,
                    hasV2SignatureBlock = true,
                    isUnityGame = false,
                    extractNativeLibs = inspected.extractNativeLibs,
                )
                val req = ApkPatcherEngine.createManifestPatchRequest(inspectResult, VrPatchConfig())
                val manifestOut = BinaryXmlPatcher.patch(origManifestBytes!!, req)
                assertEquals("Must NOT relax headtracking uses-feature on Metulas", 0, manifestOut.relaxedVrRequirementCount)

                sources.add(0, ApkSigner.ApkEntrySource.Memory("AndroidManifest.xml", manifestOut.patchedBytes, stored = false))
                sources.add(ApkSigner.ApkEntrySource.Memory("lib/arm64-v8a/libopenxr_orignl.so", origLoaderPatched!!, stored = true, alignment = 16384))
                sources.add(ApkSigner.ApkEntrySource.Memory("lib/arm64-v8a/libopenxr_loader.so", hybridArm64.readBytes(), stored = true, alignment = 16384))
                sources.add(ApkSigner.ApkEntrySource.Memory("classes${maxDex + 1}.dex", bridgeDex.readBytes(), stored = false, alignment = 4))
                sources.add(ApkSigner.ApkEntrySource.Memory("assets/openxr_patch/vr_profile.json", """{"ok":true}""".toByteArray(), stored = false))

                ApkSigner.buildAlignedAndSignedApkStreaming(zip, sources, outApk, identity)
            }

            assertTrue(outApk.exists())
            assertTrue(ApkSigner.hasApkSignatureSchemeV2Block(outApk))

            ZipFile(outApk).use { z ->
                assertTrue("libopenxr_orignl.so missing", z.getEntry("lib/arm64-v8a/libopenxr_orignl.so")?.method == ZipEntry.STORED)
                assertTrue("hybrid libopenxr_loader.so missing", z.getEntry("lib/arm64-v8a/libopenxr_loader.so")?.method == ZipEntry.STORED)
                assertTrue("classes2.dex missing", z.getEntry("classes2.dex") != null)
                assertTrue("old V44SHELL.SF should be stripped", z.getEntry("META-INF/V44SHELL.SF") == null)
            }

            val sdkRoot = System.getenv("ANDROID_SDK_ROOT")!!
            val buildTools = File(sdkRoot, "build-tools/36.0.0")
            val apksigner = File(buildTools, "apksigner")
            val zipalign = File(buildTools, "zipalign")
            val aapt2 = File(buildTools, "aapt2")

            val sigProc = ProcessBuilder(apksigner.absolutePath, "verify", "-v", "--min-sdk-version", "29", outApk.absolutePath)
                .redirectErrorStream(true).start()
            val sigOut = sigProc.inputStream.bufferedReader().readText()
            assertEquals("apksigner verify failed on patched Metulas:\n$sigOut", 0, sigProc.waitFor())

            val alignProc = ProcessBuilder(zipalign.absolutePath, "-c", "-P", "16", "4", outApk.absolutePath)
                .redirectErrorStream(true).start()
            val alignOut = alignProc.inputStream.bufferedReader().readText()
            assertEquals("zipalign -c -P 16 4 failed on patched Metulas:\n$alignOut", 0, alignProc.waitFor())

            val treeProc = ProcessBuilder(aapt2.absolutePath, "dump", "xmltree", "--file", "AndroidManifest.xml", outApk.absolutePath)
                .redirectErrorStream(true).start()
            val treeOut = treeProc.inputStream.bufferedReader().readText()
            assertEquals("aapt2 dump xmltree failed on patched Metulas:\n$treeOut", 0, treeProc.waitFor())
            val headtrackingIdx = treeOut.indexOf("android.hardware.vr.headtracking")
            assertTrue("headtracking feature missing", headtrackingIdx >= 0)
            val headtrackingSlice = treeOut.substring(headtrackingIdx, minOf(treeOut.length, headtrackingIdx + 220))
            assertTrue("headtracking required MUST stay true for Quest immersive launch:\n$headtrackingSlice", headtrackingSlice.contains("required(0x0101028e)=true"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun buildMinimalBinaryManifest(): ByteArray {
        val strings = listOf(
            "name",
            "android",
            "http://schemas.android.com/apk/res/android",
            "manifest",
            "application",
        )
        val resIds = listOf(0x01010003)
        return assembleAxml(
            strings = strings,
            resIds = resIds,
            chunks = listOf(
                startNs(1, 2),
                startElem(3, emptyList()),
                startElem(4, emptyList()),
                endElem(4),
                endElem(3),
                endNs(1, 2),
            ),
        )
    }

    private fun buildExtractNativeLibsFalseManifest(): ByteArray {
        val strings = listOf(
            "name",                                     // 0 -> 0x01010003
            "extractNativeLibs",                        // 1 -> 0x010104ea
            "android",                                  // 2
            "http://schemas.android.com/apk/res/android", // 3
            "manifest",                                 // 4
            "application",                              // 5
        )
        val resIds = listOf(0x01010003, 0x010104ea)
        return assembleAxml(
            strings = strings,
            resIds = resIds,
            chunks = listOf(
                startNs(2, 3),
                startElem(4, emptyList()),
                startElem(5, listOf(attrBool(3, 1, false))), // <application android:extractNativeLibs="false">
                endElem(5),
                endElem(4),
                endNs(2, 3),
            ),
        )
    }

    private fun buildLegacy32BitManifest(targetSdk: Int): ByteArray {
        val strings = listOf(
            "name",                                     // 0 -> 0x01010003
            "targetSdkVersion",                         // 1 -> 0x01010270
            "android",                                  // 2
            "http://schemas.android.com/apk/res/android", // 3
            "manifest",                                 // 4
            "uses-sdk",                                 // 5
            "application",                              // 6
        )
        val resIds = listOf(0x01010003, 0x01010270)
        return assembleAxml(
            strings = strings,
            resIds = resIds,
            chunks = listOf(
                startNs(2, 3),
                startElem(4, emptyList()),
                startElem(5, listOf(TestAttr(3, 1, -1, 0x10, targetSdk))), // <uses-sdk android:targetSdkVersion="19">
                endElem(5),
                startElem(6, emptyList()),
                endElem(6),
                endElem(4),
                endNs(2, 3),
            ),
        )
    }

    /**
     * Builds a realistic Meta Quest VR + Split APK binary manifest containing:
     * - <manifest android:isSplitRequired="true">
     * - <uses-feature android:name="android.hardware.vr.headtracking" android:required="true" />
     * - <application>
     *   - <uses-library android:name="com.oculus.vr.platform" android:required="true" />
     *   - <meta-data android:name="com.samsung.android.vr.application.mode" android:value="vr_only" />
     *   - <meta-data android:name="com.android.vending.splits.required" android:value="true" />
     *   - <activity><intent-filter><action MAIN/><category com.oculus.intent.category.VR/></intent-filter></activity>
     */
    private fun buildMetaQuestSplitBinaryManifest(): ByteArray {
        val strings = listOf(
            "name",                                     // 0 -> 0x01010003
            "value",                                    // 1 -> 0x01010024
            "required",                                 // 2 -> 0x0101028e
            "isSplitRequired",                          // 3 -> 0x01010591
            "android",                                  // 4
            "http://schemas.android.com/apk/res/android", // 5
            "manifest",                                 // 6
            "uses-feature",                             // 7
            "android.hardware.vr.headtracking",         // 8
            "application",                              // 9
            "uses-library",                             // 10
            "com.oculus.vr.platform",                   // 11
            "meta-data",                                // 12
            "com.samsung.android.vr.application.mode",  // 13
            "vr_only",                                  // 14
            "com.android.vending.splits.required",      // 15
            "activity",                                 // 16
            "com.unity3d.player.UnityPlayerActivity",   // 17
            "intent-filter",                            // 18
            "action",                                   // 19
            "android.intent.action.MAIN",               // 20
            "category",                                 // 21
            "com.oculus.intent.category.VR",            // 22
        )
        val resIds = listOf(0x01010003, 0x01010024, 0x0101028e, 0x01010591)
        val ns = 5

        return assembleAxml(
            strings = strings,
            resIds = resIds,
            chunks = listOf(
                startNs(4, ns),
                startElem(6, listOf(attrBool(ns, 3, true))), // <manifest android:isSplitRequired="true">
                startElem(7, listOf(attrStr(ns, 0, 8), attrBool(ns, 2, true))), // <uses-feature headtracking required=true>
                endElem(7),
                startElem(9, emptyList()), // <application>
                startElem(10, listOf(attrStr(ns, 0, 11), attrBool(ns, 2, true))), // <uses-library com.oculus.vr.platform required=true>
                endElem(10),
                startElem(12, listOf(attrStr(ns, 0, 13), attrStr(ns, 1, 14))), // <meta-data vr.application.mode="vr_only">
                endElem(12),
                startElem(12, listOf(attrStr(ns, 0, 15), attrBool(ns, 1, true))), // <meta-data splits.required=true>
                endElem(12),
                startElem(16, listOf(attrStr(ns, 0, 17))), // <activity UnityPlayerActivity>
                startElem(18, emptyList()), // <intent-filter>
                startElem(19, listOf(attrStr(ns, 0, 20))), // <action MAIN>
                endElem(19),
                startElem(21, listOf(attrStr(ns, 0, 22))), // <category OCULUS VR>
                endElem(21),
                endElem(18),
                endElem(16),
                endElem(9),
                endElem(6),
                endNs(4, ns),
            ),
        )
    }

    private data class TestAttr(val ns: Int, val name: Int, val raw: Int, val type: Int, val data: Int)

    private fun attrStr(ns: Int, nameIdx: Int, strIdx: Int) = TestAttr(ns, nameIdx, strIdx, 0x03, strIdx)
    private fun attrBool(ns: Int, nameIdx: Int, value: Boolean) = TestAttr(ns, nameIdx, -1, 0x12, if (value) -1 else 0)

    private fun startNs(prefixIdx: Int, uriIdx: Int): ByteArray = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
        putShort(0x0100); putShort(16); putInt(24)
        putInt(1); putInt(-1); putInt(prefixIdx); putInt(uriIdx)
    }.array()

    private fun endNs(prefixIdx: Int, uriIdx: Int): ByteArray = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
        putShort(0x0101); putShort(16); putInt(24)
        putInt(1); putInt(-1); putInt(prefixIdx); putInt(uriIdx)
    }.array()

    private fun startElem(nameIdx: Int, attrs: List<TestAttr>): ByteArray {
        val size = 36 + attrs.size * 20
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0102); putShort(16); putInt(size)
            putInt(2); putInt(-1); putInt(-1); putInt(nameIdx)
            putShort(20); putShort(20); putShort(attrs.size.toShort())
            putShort(0); putShort(0); putShort(0)
            attrs.forEach { a ->
                putInt(a.ns); putInt(a.name); putInt(a.raw)
                putShort(8); put(0); put(a.type.toByte()); putInt(a.data)
            }
        }.array()
    }

    private fun endElem(nameIdx: Int): ByteArray = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
        putShort(0x0103); putShort(16); putInt(24)
        putInt(2); putInt(-1); putInt(-1); putInt(nameIdx)
    }.array()

    private fun assembleAxml(strings: List<String>, resIds: List<Int>, chunks: List<ByteArray>): ByteArray {
        val strData = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        strings.forEachIndexed { idx, s ->
            offsets[idx] = strData.size()
            val bytes = s.toByteArray(StandardCharsets.UTF_8)
            strData.write(s.length)
            strData.write(bytes.size)
            strData.write(bytes)
            strData.write(0)
        }
        while (strData.size() % 4 != 0) strData.write(0)
        val paddedStr = strData.toByteArray()
        val spStringsStart = 28 + strings.size * 4
        val spSize = spStringsStart + paddedStr.size
        val sp = ByteBuffer.allocate(spSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0001)
            putShort(28)
            putInt(spSize)
            putInt(strings.size)
            putInt(0)
            putInt(1 shl 8)
            putInt(spStringsStart)
            putInt(0)
            offsets.forEach { putInt(it) }
            put(paddedStr)
        }.array()

        val resMap = ByteBuffer.allocate(8 + resIds.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0180)
            putShort(8)
            putInt(8 + resIds.size * 4)
            resIds.forEach { putInt(it) }
        }.array()

        val body = ByteArrayOutputStream().apply {
            write(sp)
            write(resMap)
            chunks.forEach { write(it) }
        }.toByteArray()

        return ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0003)
            putShort(8)
            putInt(8 + body.size)
            put(body)
        }.array()
    }
}
