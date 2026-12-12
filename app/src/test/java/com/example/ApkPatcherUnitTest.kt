package com.example

import com.example.patcher.ApkSigner
import com.example.patcher.BinaryXmlPatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

class ApkPatcherUnitTest {

    @Test
    fun binaryXmlPatcher_injectsOpenXrPermissionsFeaturesAndMetaDataCleanly() {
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
                "com.samsung.android.vr.application.mode" to "vr_only",
                "openxr.patcher.curvature_k1" to "0.240",
            ),
        )

        val result = BinaryXmlPatcher.patch(sampleAxml, req)
        assertEquals(3, result.addedPermissions.size)
        assertEquals(3, result.addedFeatures.size)
        assertEquals(2, result.addedMetaData.size)

        val after = BinaryXmlPatcher.inspect(result.patchedBytes)
        assertTrue("org.khronos.openxr.permission.OPENXR" in after.permissions)
        assertTrue("android.hardware.vr.headtracking" in after.features)
        assertTrue("openxr.patcher.curvature_k1" in after.metaDataNames)

        // Idempotency check: re-patching same request adds 0 duplicates
        val secondPass = BinaryXmlPatcher.patch(result.patchedBytes, req)
        assertTrue(secondPass.addedPermissions.isEmpty())
        assertTrue(secondPass.addedFeatures.isEmpty())
        assertTrue(secondPass.addedMetaData.isEmpty())
    }

    @Test
    fun apkSigner_createsAlignedV1AndV2SignedApk() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "xr_signer_test_${System.nanoTime()}")
        tempDir.mkdirs()
        try {
            val identity = ApkSigner.loadOrCreateIdentity(File(tempDir, "ks"))
            assertTrue(identity.sha256Fingerprint.contains(":"))

            val outApk = File(tempDir, "patched_test.apk")
            val entries = listOf(
                ApkSigner.ZipInputEntry("AndroidManifest.xml", buildMinimalBinaryManifest(), stored = false),
                ApkSigner.ZipInputEntry("resources.arsc", ByteArray(128) { 0x42 }, stored = true, alignment = 4),
                ApkSigner.ZipInputEntry("lib/arm64-v8a/libdummy.so", ByteArray(256) { 0x7F }, stored = true, alignment = 4096),
                ApkSigner.ZipInputEntry("assets/openxr_patch/vr_profile.json", """{"openxr":true}""".toByteArray(), stored = false),
            )

            ApkSigner.buildAlignedAndSignedApk(entries, outApk, identity)
            assertTrue(outApk.exists() && outApk.length() > 500)
            assertTrue(
                "Output APK must include valid APK Signature Scheme v2 Signing Block",
                ApkSigner.hasApkSignatureSchemeV2Block(outApk),
            )

            ZipFile(outApk).use { zip ->
                assertTrue(zip.getEntry("AndroidManifest.xml") != null)
                assertTrue(zip.getEntry("assets/openxr_patch/vr_profile.json") != null)
                assertTrue(zip.getEntry("META-INF/MANIFEST.MF") != null)
                assertTrue(zip.getEntry("META-INF/CERT.SF") != null)
                assertTrue(zip.getEntry("META-INF/CERT.RSA") != null)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun realDebugApk_streamingPatchAndSignProducesValidApk() {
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
                    val stored = e.method == java.util.zip.ZipEntry.STORED || e.name == "resources.arsc"
                    sources.add(
                        ApkSigner.ApkEntrySource.FromZip(
                            name = e.name,
                            zipEntry = e,
                            stored = stored,
                            alignment = if (e.name.endsWith(".so")) 16384 else 4,
                        )
                    )
                }

                val patched = BinaryXmlPatcher.patch(
                    manifestBytes!!,
                    BinaryXmlPatcher.PatchRequest(
                        permissions = listOf("org.khronos.openxr.permission.OPENXR", "com.oculus.permission.HAND_TRACKING"),
                        optionalFeatures = listOf("android.hardware.vr.headtracking", "oculus.software.handtracking"),
                        metaData = listOf("com.oculus.supportedDevices" to "all", "openxr.patcher.curvature_k1" to "0.240"),
                    ),
                )
                sources.add(0, ApkSigner.ApkEntrySource.Memory("AndroidManifest.xml", patched.patchedBytes, stored = false))
                sources.add(ApkSigner.ApkEntrySource.Memory("assets/openxr_patch/vr_profile.json", """{"ok":true}""".toByteArray(), stored = false))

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

            // Verify using Android SDK apksigner & zipalign if available in environment
            val sdkRoot = System.getenv("ANDROID_SDK_ROOT")
            if (sdkRoot != null) {
                val buildTools = File(sdkRoot, "build-tools/36.0.0")
                val apksigner = File(buildTools, "apksigner")
                val zipalign = File(buildTools, "zipalign")
                if (apksigner.exists()) {
                    val proc = ProcessBuilder(apksigner.absolutePath, "verify", outApk.absolutePath).start()
                    assertEquals("apksigner verify failed", 0, proc.waitFor())
                }
                if (zipalign.exists()) {
                    val proc = ProcessBuilder(zipalign.absolutePath, "-c", "-P", "16", "4", outApk.absolutePath).start()
                    assertEquals("zipalign -c -P 16 4 failed", 0, proc.waitFor())
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * Builds a spec-compliant minimal Android binary XML manifest containing:
     * <manifest xmlns:android="http://schemas.android.com/apk/res/android"><application /></manifest>
     */
    private fun buildMinimalBinaryManifest(): ByteArray {
        val strings = listOf(
            "name",
            "android",
            "http://schemas.android.com/apk/res/android",
            "manifest",
            "application",
        )
        val resIds = listOf(0x01010003)

        // StringPool (UTF-8)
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
            putShort(0x0001) // RES_STRING_POOL_TYPE
            putShort(28)
            putInt(spSize)
            putInt(strings.size)
            putInt(0) // styleCount
            putInt(1 shl 8) // UTF8_FLAG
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

        val startNs = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0100); putShort(16); putInt(24)
            putInt(1); putInt(-1); putInt(1); putInt(2)
        }.array()

        fun startElem(nameIdx: Int): ByteArray = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0102); putShort(16); putInt(36)
            putInt(2); putInt(-1); putInt(-1); putInt(nameIdx)
            putShort(20); putShort(20); putShort(0); putShort(0); putShort(0); putShort(0)
        }.array()

        fun endElem(nameIdx: Int): ByteArray = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0103); putShort(16); putInt(24)
            putInt(2); putInt(-1); putInt(-1); putInt(nameIdx)
        }.array()

        val endNs = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0101); putShort(16); putInt(24)
            putInt(3); putInt(-1); putInt(1); putInt(2)
        }.array()

        val body = ByteArrayOutputStream().apply {
            write(sp)
            write(resMap)
            write(startNs)
            write(startElem(3)) // <manifest>
            write(startElem(4)) // <application>
            write(endElem(4))   // </application>
            write(endElem(3))   // </manifest>
            write(endNs)
        }.toByteArray()

        return ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0003)
            putShort(8)
            putInt(8 + body.size)
            put(body)
        }.array()
    }
}
