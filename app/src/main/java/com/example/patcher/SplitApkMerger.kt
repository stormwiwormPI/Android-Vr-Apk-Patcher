package com.example.patcher

import android.os.Build
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Detects and unpacks Split APK bundles (.apks, .xapk, .apkm, .zip) commonly used by
 * Unity, Unreal Engine, and Google Play games so base + native ABI + asset packs merge
 * seamlessly into a single standalone installable APK.
 */
object SplitApkMerger {

    data class ExtractedBundle(
        val isSplitBundle: Boolean,
        val baseApk: File,
        val extraSplitApks: List<File>,
        val hasEmbeddedObb: Boolean,
        val summary: String?,
    )

    private val KNOWN_ABI_MARKERS = mapOf(
        "arm64_v8a" to "arm64-v8a",
        "arm64-v8a" to "arm64-v8a",
        "armeabi_v7a" to "armeabi-v7a",
        "armeabi-v7a" to "armeabi-v7a",
        "x86_64" to "x86_64",
        "x86" to "x86",
    )

    fun prepareInput(importedFile: File, workspaceDir: File): ExtractedBundle {
        // Fast check: standard APK has AndroidManifest.xml at top level
        ZipFile(importedFile).use { zip ->
            if (zip.getEntry("AndroidManifest.xml") != null) {
                return ExtractedBundle(
                    isSplitBundle = false,
                    baseApk = importedFile,
                    extraSplitApks = emptyList(),
                    hasEmbeddedObb = false,
                    summary = null,
                )
            }

            // Otherwise check if this is an .apks / .xapk / .apkm / .zip containing inner *.apk files
            val innerApkEntries = mutableListOf<String>()
            var hasObb = false
            val eEnum = zip.entries()
            while (eEnum.hasMoreElements()) {
                val e = eEnum.nextElement()
                if (e.isDirectory) continue
                val lower = e.name.lowercase(Locale.US)
                if (lower.endsWith(".apk")) {
                    innerApkEntries.add(e.name)
                } else if (lower.endsWith(".obb")) {
                    hasObb = true
                }
            }

            require(innerApkEntries.isNotEmpty()) {
                "Selected file is neither a standard .apk nor a split .apks/.xapk bundle (missing AndroidManifest.xml)."
            }

            val splitsDir = File(workspaceDir, "splits_extracted").apply {
                deleteRecursively()
                mkdirs()
            }

            val extractedApks = mutableListOf<File>()
            val buffer = ByteArray(64 * 1024)
            innerApkEntries.forEachIndexed { idx, entryName ->
                val ze = zip.getEntry(entryName) ?: return@forEachIndexed
                val cleanName = entryName.substringAfterLast('/')
                    .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val outFile = File(splitsDir, "${idx}_$cleanName")
                zip.getInputStream(ze).use { input ->
                    outFile.outputStream().buffered(64 * 1024).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
                extractedApks.add(outFile)
            }

            // Identify base APK (prefers base.apk or the APK containing classes.dex + AndroidManifest.xml without split= attribute)
            val baseApk = pickBaseApk(extractedApks)
                ?: error("Split bundle does not contain a recognizable base APK.")

            val deviceAbis = getPreferredAbis()
            val selectedExtras = selectCompatibleSplits(
                allApks = extractedApks,
                baseApk = baseApk,
                preferredAbis = deviceAbis,
            )

            val summary = buildString {
                append("Split bundle (${1 + selectedExtras.size} APKs merged")
                if (hasObb) append(" • includes OBB")
                append(")")
            }

            return ExtractedBundle(
                isSplitBundle = true,
                baseApk = baseApk,
                extraSplitApks = selectedExtras,
                hasEmbeddedObb = hasObb,
                summary = summary,
            )
        }
    }

    private fun pickBaseApk(apks: List<File>): File? {
        apks.firstOrNull {
            val n = it.name.substringAfter('_').lowercase(Locale.US)
            n == "base.apk" || n == "base-master.apk"
        }?.let { return it }

        // In .xapk files, base APK is often named "<package.name>.apk" and has classes.dex
        val candidates = apks.filter { apk ->
            val n = apk.name.substringAfter('_').lowercase(Locale.US)
            !n.startsWith("config.") && !n.startsWith("split_config.") && !n.contains("assetpack")
        }
        for (c in candidates) {
            val hasDexAndManifest = runCatching {
                ZipFile(c).use { z ->
                    z.getEntry("AndroidManifest.xml") != null &&
                        (z.getEntry("classes.dex") != null || z.getEntry("resources.arsc") != null)
                }
            }.getOrDefault(false)
            if (hasDexAndManifest) return c
        }
        return apks.maxByOrNull { it.length() }
    }

    private fun selectCompatibleSplits(
        allApks: List<File>,
        baseApk: File,
        preferredAbis: List<String>,
    ): List<File> {
        val others = allApks.filter { it.absolutePath != baseApk.absolutePath }
        val abiSplits = mutableListOf<Pair<String, File>>()
        val assetOrOtherSplits = mutableListOf<File>()

        for (split in others) {
            val detectedAbi = detectSplitAbi(split)
            if (detectedAbi != null) {
                abiSplits.add(detectedAbi to split)
            } else {
                // Keep UnityDataAssetPack / InstallTime / asset splits (skip conflicting non-ABI language/density splits that only duplicate resources.arsc unless they add assets/lib)
                val contributesAssetsOrLibs = runCatching {
                    ZipFile(split).use { z ->
                        val en = z.entries()
                        var useful = false
                        while (en.hasMoreElements()) {
                            val name = en.nextElement().name
                            if (name.startsWith("assets/") || name.startsWith("lib/") || name.endsWith(".dex")) {
                                useful = true
                                break
                            }
                        }
                        useful
                    }
                }.getOrDefault(false)
                if (contributesAssetsOrLibs) {
                    assetOrOtherSplits.add(split)
                }
            }
        }

        val chosenAbiSplits = mutableListOf<File>()
        if (abiSplits.isNotEmpty()) {
            // Keep all ARM splits (arm64-v8a, armeabi-v7a, armeabi) so ApkPatcherEngine can apply
            // the user's ABI mode and prune incomplete ABI directories safely.
            val armSplits = abiSplits
                .filter { (abi, _) -> abi == "arm64-v8a" || abi == "armeabi-v7a" || abi == "armeabi" }
                .distinctBy { it.first }
                .map { it.second }
            if (armSplits.isNotEmpty()) {
                chosenAbiSplits.addAll(armSplits)
            } else {
                val matched = preferredAbis.firstNotNullOfOrNull { pref ->
                    abiSplits.firstOrNull { it.first == pref }?.second
                } ?: abiSplits.first().second
                chosenAbiSplits.add(matched)
            }
        }

        return chosenAbiSplits + assetOrOtherSplits
    }

    private fun detectSplitAbi(splitApk: File): String? {
        val lowerName = splitApk.name.lowercase(Locale.US)
        for ((marker, abi) in KNOWN_ABI_MARKERS) {
            if (lowerName.contains(marker)) return abi
        }
        return runCatching {
            ZipFile(splitApk).use { z ->
                val en = z.entries()
                while (en.hasMoreElements()) {
                    val name = en.nextElement().name
                    if (name.startsWith("lib/") && name.endsWith(".so")) {
                        val parts = name.split("/")
                        if (parts.size >= 3) return@use parts[1]
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun getPreferredAbis(): List<String> {
        return try {
            Build.SUPPORTED_ABIS?.toList()?.takeIf { it.isNotEmpty() }
                ?: listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        } catch (_: Throwable) {
            listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }
    }
}
