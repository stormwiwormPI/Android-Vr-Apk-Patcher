package com.example.patcher

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin Android Binary XML (AXML) parser and surgical patcher.
 *
 * Supports Unity, Unreal Engine (UE4/UE5), Godot, Meta Quest / OpenXR VR games, and standard
 * Android apps by:
 * - Appending strings without re-indexing existing StringPool entries
 * - Encoding real Android boolean values (TYPE_INT_BOOLEAN) for <meta-data> & <uses-feature>
 * - Resolving attributes via Android resource IDs even on obfuscated/stripped manifests
 * - Relaxing strict VR/Oculus <uses-feature> and <uses-library> android:required="true" -> "false"
 * - Ensuring Meta Quest VR-only MAIN activities include android.intent.category.LAUNCHER when needed
 * - Stripping split-APK requirement flags when merging .apks / .xapk game bundles
 */
object BinaryXmlPatcher {

    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_NAMESPACE_TYPE = 0x0100
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103

    private const val SORTED_FLAG = 1 shl 0
    private const val UTF8_FLAG = 1 shl 8

    // Android framework attribute resource IDs (sorted ascending)
    private const val ATTR_RES_NAME = 0x01010003
    private const val ATTR_RES_AUTHORITIES = 0x01010018
    private const val ATTR_RES_VALUE = 0x01010024
    private const val ATTR_RES_TARGET_SDK_VERSION = 0x01010270
    private const val ATTR_RES_REQUIRED = 0x0101028e
    private const val ATTR_RES_EXTRACT_NATIVE_LIBS = 0x010104ea
    private const val ATTR_RES_IS_SPLIT_REQUIRED = 0x01010591

    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_HEX = 0x11
    private const val TYPE_INT_BOOLEAN = 0x12

    private const val ANDROID_NS_URI = "http://schemas.android.com/apk/res/android"
    private const val ACTION_MAIN = "android.intent.action.MAIN"
    private const val CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER"
    private const val CATEGORY_OCULUS_VR = "com.oculus.intent.category.VR"
    private const val CATEGORY_INFO = "android.intent.category.INFO"

    private val SPLIT_META_NAMES_TO_STRIP = setOf(
        "com.android.vending.splits.required",
        "com.android.vending.splits",
        "com.android.vending.derived.apk.id",
    )

    data class PatchRequest(
        val permissions: List<String>,
        val optionalFeatures: List<String>,
        val metaData: List<Pair<String, String>>,
        val booleanMetaData: List<Pair<String, Boolean>> = emptyList(),
        val stripSplitFlags: Boolean = false,
        val relaxVrRequirements: Boolean = false,
        val ensureLauncherCategory: Boolean = false,
        val softenVrOnlyMode: Boolean = false,
        val forceExtractNativeLibs: Boolean = false,
        val injectOpenXrBrokerQueries: Boolean = false,
        val minTargetSdkVersion: Int? = null,
    )

    data class PatchOutput(
        val patchedBytes: ByteArray,
        val addedPermissions: List<String>,
        val addedFeatures: List<String>,
        val addedMetaData: List<Pair<String, String>>,
        val strippedSplitFlags: Boolean = false,
        val relaxedVrRequirementCount: Int = 0,
        val addedLauncherCategory: Boolean = false,
        val softenedVrOnlyMode: Boolean = false,
        val forcedExtractNativeLibs: Boolean = false,
        val addedOpenXrBrokerQueries: Boolean = false,
        val bumpedLegacyTargetSdkFrom: Int? = null,
    )

    data class InspectInfo(
        val permissions: Set<String>,
        val features: Set<String>,
        val metaDataNames: Set<String>,
        val extractNativeLibs: Boolean? = null,
        val targetSdkVersion: Int? = null,
        val hasOpenXrBrokerQueries: Boolean = false,
        val isSplitRequired: Boolean = false,
        val hasSplitsMeta: Boolean = false,
        val hasUnityActivity: Boolean = false,
        val hasUnrealActivity: Boolean = false,
        val hasMetaQuestManifest: Boolean = false,
        val strictVrRequirementCount: Int = 0,
        val hasVrOnlyModeMeta: Boolean = false,
        val missingPhoneLauncherCategory: Boolean = false,
    )

    fun inspect(axmlBytes: ByteArray): InspectInfo {
        val parsed = parseAxml(axmlBytes)
        return collectExistingEntries(parsed)
    }

    fun patch(axmlBytes: ByteArray, request: PatchRequest): PatchOutput {
        val parsed = parseAxml(axmlBytes)
        val existing = collectExistingEntries(parsed)

        val permissionsToAdd = request.permissions.distinct().filterNot { it in existing.permissions }
        val featuresToAdd = request.optionalFeatures.distinct().filterNot { it in existing.features }
        val stringMetaToAdd = request.metaData
            .distinctBy { it.first }
            .filterNot { it.first in existing.metaDataNames }
        val stringMetaKeys = stringMetaToAdd.mapTo(HashSet()) { it.first }
        val boolMetaToAdd = request.booleanMetaData
            .distinctBy { it.first }
            .filterNot { it.first in existing.metaDataNames || it.first in stringMetaKeys }

        val needsSplitStrip = request.stripSplitFlags && (existing.isSplitRequired || existing.hasSplitsMeta)
        val needsVrRelax = request.relaxVrRequirements && existing.strictVrRequirementCount > 0
        val needsLauncherCat = request.ensureLauncherCategory && existing.missingPhoneLauncherCategory
        val needsVrOnlySoften = request.softenVrOnlyMode && existing.hasVrOnlyModeMeta
        val needsExtractNativeLibs = request.forceExtractNativeLibs && existing.extractNativeLibs == false
        val needsOpenXrQueries = request.injectOpenXrBrokerQueries && !existing.hasOpenXrBrokerQueries
        val minTargetSdk = request.minTargetSdkVersion
        val needsTargetSdkBump = minTargetSdk != null &&
            existing.targetSdkVersion != null &&
            existing.targetSdkVersion in 1 until minTargetSdk

        if (permissionsToAdd.isEmpty() &&
            featuresToAdd.isEmpty() &&
            stringMetaToAdd.isEmpty() &&
            boolMetaToAdd.isEmpty() &&
            !needsSplitStrip &&
            !needsVrRelax &&
            !needsLauncherCat &&
            !needsVrOnlySoften &&
            !needsExtractNativeLibs &&
            !needsOpenXrQueries &&
            !needsTargetSdkBump
        ) {
            return PatchOutput(
                patchedBytes = axmlBytes,
                addedPermissions = emptyList(),
                addedFeatures = emptyList(),
                addedMetaData = emptyList(),
            )
        }

        val strings = parsed.strings.toMutableList()
        val resIds = parsed.resourceIds.toMutableList()

        fun ensureString(value: String): Int {
            val idx = strings.indexOf(value)
            if (idx >= 0) return idx
            strings.add(value)
            return strings.lastIndex
        }

        fun ensureAttrResource(attrName: String, resId: Int): Int {
            val existingResIdx = resIds.indexOf(resId)
            if (existingResIdx >= 0 && existingResIdx < strings.size) {
                return existingResIdx
            }
            val newIdx = strings.size
            strings.add(attrName)
            while (resIds.size < newIdx) {
                resIds.add(0)
            }
            resIds.add(resId)
            return newIdx
        }

        val androidNsIdx = parsed.androidNsUriIndex.takeIf { it >= 0 }
            ?: strings.indexOf(ANDROID_NS_URI).takeIf { it >= 0 }
            ?: ensureString(ANDROID_NS_URI)
        val hasAnyNewMeta = stringMetaToAdd.isNotEmpty() || boolMetaToAdd.isNotEmpty()
        val needsNameAttr = permissionsToAdd.isNotEmpty() ||
            featuresToAdd.isNotEmpty() ||
            hasAnyNewMeta ||
            needsLauncherCat ||
            needsOpenXrQueries
        val nameAttrIdx = if (needsNameAttr) ensureAttrResource("name", ATTR_RES_NAME) else -1
        val authoritiesAttrIdx = if (needsOpenXrQueries) ensureAttrResource("authorities", ATTR_RES_AUTHORITIES) else -1
        val valueAttrIdx = if (hasAnyNewMeta) ensureAttrResource("value", ATTR_RES_VALUE) else -1
        val requiredAttrIdx = if (featuresToAdd.isNotEmpty()) ensureAttrResource("required", ATTR_RES_REQUIRED) else -1

        val usesPermissionTagIdx = if (permissionsToAdd.isNotEmpty()) ensureString("uses-permission") else -1
        val usesFeatureTagIdx = if (featuresToAdd.isNotEmpty()) ensureString("uses-feature") else -1
        val metaDataTagIdx = if (hasAnyNewMeta) ensureString("meta-data") else -1
        val categoryTagIdx = if (needsLauncherCat) ensureString("category") else -1
        val launcherCategoryStrIdx = if (needsLauncherCat) ensureString(CATEGORY_LAUNCHER) else -1
        val dualStrIdx = if (needsVrOnlySoften) ensureString("dual") else -1

        val manifestInsertChunks = mutableListOf<ByteArray>()
        for (perm in permissionsToAdd) {
            val permStrIdx = ensureString(perm)
            manifestInsertChunks.add(
                buildStartElement(
                    tagNameIdx = usesPermissionTagIdx,
                    attributes = listOf(
                        EncodedAttr(
                            nsIdx = androidNsIdx,
                            nameIdx = nameAttrIdx,
                            rawValueIdx = permStrIdx,
                            dataType = TYPE_STRING,
                            data = permStrIdx,
                        )
                    ),
                )
            )
            manifestInsertChunks.add(buildEndElement(usesPermissionTagIdx))
        }

        for (feature in featuresToAdd) {
            val featStrIdx = ensureString(feature)
            // Attributes sorted by Android resource ID ascending: name (0x01010003) < required (0x0101028e)
            manifestInsertChunks.add(
                buildStartElement(
                    tagNameIdx = usesFeatureTagIdx,
                    attributes = listOf(
                        EncodedAttr(
                            nsIdx = androidNsIdx,
                            nameIdx = nameAttrIdx,
                            rawValueIdx = featStrIdx,
                            dataType = TYPE_STRING,
                            data = featStrIdx,
                        ),
                        EncodedAttr(
                            nsIdx = androidNsIdx,
                            nameIdx = requiredAttrIdx,
                            rawValueIdx = -1,
                            dataType = TYPE_INT_BOOLEAN,
                            data = 0, // false
                        ),
                    ),
                )
            )
            manifestInsertChunks.add(buildEndElement(usesFeatureTagIdx))
        }

        if (needsOpenXrQueries) {
            // Android 11+ (API 30+) Package Visibility <queries> so libopenxr_loader.so can discover
            // the Khronos OpenXR Runtime Broker and phone OpenXR compositors (e.g. Monado Android).
            val queriesTagIdx = ensureString("queries")
            val providerTagIdx = ensureString("provider")
            val intentTagIdx = ensureString("intent")
            val actionTagIdx = ensureString("action")
            val brokerAuthStrIdx = ensureString("org.khronos.openxr.runtime_broker")
            val sysBrokerAuthStrIdx = ensureString("org.khronos.openxr.system_runtime_broker")
            val runtimeServiceStrIdx = ensureString("org.khronos.openxr.OpenXRRuntimeService")
            val apiLayerServiceStrIdx = ensureString("org.khronos.openxr.OpenXRApiLayerService")

            manifestInsertChunks.add(buildStartElement(queriesTagIdx, emptyList()))
            for (authStrIdx in listOf(brokerAuthStrIdx, sysBrokerAuthStrIdx)) {
                manifestInsertChunks.add(
                    buildStartElement(
                        tagNameIdx = providerTagIdx,
                        attributes = listOf(
                            EncodedAttr(
                                nsIdx = androidNsIdx,
                                nameIdx = authoritiesAttrIdx,
                                rawValueIdx = authStrIdx,
                                dataType = TYPE_STRING,
                                data = authStrIdx,
                            )
                        ),
                    )
                )
                manifestInsertChunks.add(buildEndElement(providerTagIdx))
            }
            for (actionStrIdx in listOf(runtimeServiceStrIdx, apiLayerServiceStrIdx)) {
                manifestInsertChunks.add(buildStartElement(intentTagIdx, emptyList()))
                manifestInsertChunks.add(
                    buildStartElement(
                        tagNameIdx = actionTagIdx,
                        attributes = listOf(
                            EncodedAttr(
                                nsIdx = androidNsIdx,
                                nameIdx = nameAttrIdx,
                                rawValueIdx = actionStrIdx,
                                dataType = TYPE_STRING,
                                data = actionStrIdx,
                            )
                        ),
                    )
                )
                manifestInsertChunks.add(buildEndElement(actionTagIdx))
                manifestInsertChunks.add(buildEndElement(intentTagIdx))
            }
            manifestInsertChunks.add(buildEndElement(queriesTagIdx))
        }

        val applicationInsertChunks = mutableListOf<ByteArray>()
        for ((key, value) in stringMetaToAdd) {
            val keyStrIdx = ensureString(key)
            val valStrIdx = ensureString(value)
            applicationInsertChunks.add(
                buildStartElement(
                    tagNameIdx = metaDataTagIdx,
                    attributes = listOf(
                        EncodedAttr(
                            nsIdx = androidNsIdx,
                            nameIdx = nameAttrIdx,
                            rawValueIdx = keyStrIdx,
                            dataType = TYPE_STRING,
                            data = keyStrIdx,
                        ),
                        EncodedAttr(
                            nsIdx = androidNsIdx,
                            nameIdx = valueAttrIdx,
                            rawValueIdx = valStrIdx,
                            dataType = TYPE_STRING,
                            data = valStrIdx,
                        ),
                    ),
                )
            )
            applicationInsertChunks.add(buildEndElement(metaDataTagIdx))
        }

        for ((key, boolVal) in boolMetaToAdd) {
            val keyStrIdx = ensureString(key)
            applicationInsertChunks.add(
                buildStartElement(
                    tagNameIdx = metaDataTagIdx,
                    attributes = listOf(
                        EncodedAttr(
                            nsIdx = androidNsIdx,
                            nameIdx = nameAttrIdx,
                            rawValueIdx = keyStrIdx,
                            dataType = TYPE_STRING,
                            data = keyStrIdx,
                        ),
                        EncodedAttr(
                            nsIdx = androidNsIdx,
                            nameIdx = valueAttrIdx,
                            rawValueIdx = -1,
                            dataType = TYPE_INT_BOOLEAN,
                            data = if (boolVal) -1 else 0,
                        ),
                    ),
                )
            )
            applicationInsertChunks.add(buildEndElement(metaDataTagIdx))
        }

        // Depth-tracked search for <application> and VR-only <intent-filter> needing LAUNCHER category
        var applicationStartIdx = -1
        var applicationEndIdx = -1
        var launcherInsertEndFilterIdx = -1
        var depth = 0
        var applicationDepth = -1
        var inIntentFilter = false
        var filterHasMain = false
        var filterHasLauncher = false
        var filterHasVrOrInfo = false

        parsed.xmlChunks.forEachIndexed { idx, chunk ->
            when (chunk.type) {
                RES_XML_START_ELEMENT_TYPE -> {
                    depth++
                    if (chunk.tagName == "application" && applicationStartIdx < 0) {
                        applicationStartIdx = idx
                        applicationDepth = depth
                    } else if (chunk.tagName == "intent-filter") {
                        inIntentFilter = true
                        filterHasMain = false
                        filterHasLauncher = false
                        filterHasVrOrInfo = false
                    } else if (inIntentFilter) {
                        val attrName = chunk.attrs["name"]
                        if (chunk.tagName == "action" && attrName == ACTION_MAIN) {
                            filterHasMain = true
                        } else if (chunk.tagName == "category") {
                            if (attrName == CATEGORY_LAUNCHER) filterHasLauncher = true
                            if (attrName == CATEGORY_OCULUS_VR || attrName == CATEGORY_INFO) {
                                filterHasVrOrInfo = true
                            }
                        }
                    }
                }
                RES_XML_END_ELEMENT_TYPE -> {
                    if (chunk.tagName == "application" && depth == applicationDepth && applicationEndIdx < 0) {
                        applicationEndIdx = idx
                    } else if (chunk.tagName == "intent-filter" && inIntentFilter) {
                        if (needsLauncherCat &&
                            launcherInsertEndFilterIdx < 0 &&
                            filterHasMain &&
                            filterHasVrOrInfo &&
                            !filterHasLauncher
                        ) {
                            launcherInsertEndFilterIdx = idx
                        }
                        inIntentFilter = false
                    }
                    depth = (depth - 1).coerceAtLeast(0)
                }
            }
        }

        require(applicationStartIdx >= 0 && applicationEndIdx > applicationStartIdx) {
            "Could not locate <application> element inside binary AndroidManifest.xml"
        }

        // Reassemble XML chunks with insertions, VR requirement relaxation, and split-APK flag stripping
        val finalXmlChunks = mutableListOf<ByteArray>()
        var skipUntilMetaDataEnd = false
        var actuallyStrippedSplit = false
        var relaxedCount = 0
        var actuallyAddedLauncher = false
        var actuallySoftenedVrOnly = false
        var actuallyForcedExtractNativeLibs = false
        var bumpedLegacyTargetSdkFrom: Int? = null

        parsed.xmlChunks.forEachIndexed { idx, chunk ->
            if (idx == applicationStartIdx && manifestInsertChunks.isNotEmpty()) {
                finalXmlChunks.addAll(manifestInsertChunks)
            }
            if (idx == applicationEndIdx && applicationInsertChunks.isNotEmpty()) {
                finalXmlChunks.addAll(applicationInsertChunks)
            }
            if (idx == launcherInsertEndFilterIdx && categoryTagIdx >= 0 && launcherCategoryStrIdx >= 0) {
                finalXmlChunks.add(
                    buildStartElement(
                        tagNameIdx = categoryTagIdx,
                        attributes = listOf(
                            EncodedAttr(
                                nsIdx = androidNsIdx,
                                nameIdx = nameAttrIdx,
                                rawValueIdx = launcherCategoryStrIdx,
                                dataType = TYPE_STRING,
                                data = launcherCategoryStrIdx,
                            )
                        ),
                    )
                )
                finalXmlChunks.add(buildEndElement(categoryTagIdx))
                actuallyAddedLauncher = true
            }

            if (skipUntilMetaDataEnd) {
                if (chunk.type == RES_XML_END_ELEMENT_TYPE && chunk.tagName == "meta-data") {
                    skipUntilMetaDataEnd = false
                }
                return@forEachIndexed
            }

            if (request.stripSplitFlags &&
                chunk.type == RES_XML_START_ELEMENT_TYPE &&
                chunk.tagName == "meta-data" &&
                chunk.attrs["name"] in SPLIT_META_NAMES_TO_STRIP
            ) {
                skipUntilMetaDataEnd = true
                actuallyStrippedSplit = true
                return@forEachIndexed
            }

            var rawChunkBytes = chunk.rawBytes

            // 1. Strip android:isSplitRequired="true" -> "false" on merged split APKs
            if (request.stripSplitFlags &&
                chunk.type == RES_XML_START_ELEMENT_TYPE &&
                (chunk.tagName == "manifest" || chunk.tagName == "application") &&
                chunk.isSplitRequiredAttrOffset >= 0
            ) {
                val patchedChunk = rawChunkBytes.copyOf()
                if (writeInt32Le(patchedChunk, chunk.isSplitRequiredAttrOffset + 16, 0)) {
                    rawChunkBytes = patchedChunk
                    actuallyStrippedSplit = true
                }
            }

            // 2. Relax strict android:required="true" -> "false" on VR/Quest <uses-library> entries only.
            // Never flip <uses-feature android:name="android.hardware.vr.headtracking" android:required="true"/>
            // to false: Android sideloading already allows required <uses-feature> on phones, while Meta Quest
            // Horizon OS requires headtracking required="true" to launch in immersive VR instead of hanging in 2D.
            if (request.relaxVrRequirements &&
                chunk.type == RES_XML_START_ELEMENT_TYPE &&
                chunk.tagName == "uses-library" &&
                chunk.requiredTrueAttrOffset >= 0 &&
                isStrictVrRequirementName(chunk.attrs["name"].orEmpty())
            ) {
                val patchedChunk = rawChunkBytes.copyOf()
                if (writeInt32Le(patchedChunk, chunk.requiredTrueAttrOffset + 16, 0)) {
                    rawChunkBytes = patchedChunk
                    relaxedCount++
                }
            }

            // 3. Soften com.samsung.android.vr.application.mode="vr_only" -> "dual" for phone/universal compatibility
            if (needsVrOnlySoften &&
                dualStrIdx >= 0 &&
                chunk.type == RES_XML_START_ELEMENT_TYPE &&
                chunk.tagName == "meta-data" &&
                chunk.attrs["name"] == "com.samsung.android.vr.application.mode" &&
                chunk.attrs["value"].equals("vr_only", ignoreCase = true) &&
                chunk.valueStringAttrOffset >= 0
            ) {
                val patchedChunk = rawChunkBytes.copyOf()
                val off = chunk.valueStringAttrOffset
                // Update both rawValueIdx (off + 8) and Res_value.data (off + 16) to dualStrIdx
                if (writeInt32Le(patchedChunk, off + 8, dualStrIdx) &&
                    writeInt32Le(patchedChunk, off + 16, dualStrIdx)
                ) {
                    rawChunkBytes = patchedChunk
                    actuallySoftenedVrOnly = true
                }
            }

            // 4. Flip android:extractNativeLibs="false" -> "true" on <application> for Unity/armeabi-v7a stability
            if (needsExtractNativeLibs &&
                chunk.type == RES_XML_START_ELEMENT_TYPE &&
                chunk.tagName == "application" &&
                chunk.extractNativeLibsFalseAttrOffset >= 0
            ) {
                val patchedChunk = rawChunkBytes.copyOf()
                if (writeInt32Le(patchedChunk, chunk.extractNativeLibsFalseAttrOffset + 16, -1)) {
                    rawChunkBytes = patchedChunk
                    actuallyForcedExtractNativeLibs = true
                }
            }

            // 5. Bump legacy android:targetSdkVersion < 24 on <uses-sdk> so Android 14+ allows installing 32-bit games
            if (needsTargetSdkBump &&
                minTargetSdk != null &&
                chunk.type == RES_XML_START_ELEMENT_TYPE &&
                chunk.tagName == "uses-sdk" &&
                chunk.targetSdkAttrOffset >= 0 &&
                chunk.targetSdkVersion != null &&
                chunk.targetSdkVersion < minTargetSdk
            ) {
                val patchedChunk = rawChunkBytes.copyOf()
                val off = chunk.targetSdkAttrOffset
                if (writeInt32Le(patchedChunk, off + 8, -1) &&
                    writeInt32Le(patchedChunk, off + 16, minTargetSdk)
                ) {
                    rawChunkBytes = patchedChunk
                    bumpedLegacyTargetSdkFrom = chunk.targetSdkVersion
                }
            }

            finalXmlChunks.add(rawChunkBytes)
        }

        val rebuiltStringPool = encodeStringPool(
            strings = strings,
            isUtf8 = parsed.isUtf8,
            originalFlags = parsed.stringPoolFlags and SORTED_FLAG.inv(),
            styleCount = parsed.styleCount,
            rawStyleOffsets = parsed.rawStyleOffsets,
            rawStylesData = parsed.rawStylesData,
        )
        val rebuiltResMap = encodeResourceMap(resIds)

        val bodyStream = ByteArrayOutputStream()
        bodyStream.write(rebuiltStringPool)
        bodyStream.write(rebuiltResMap)
        for (chunkBytes in finalXmlChunks) {
            bodyStream.write(chunkBytes)
        }
        val bodyBytes = bodyStream.toByteArray()
        val totalSize = 8 + bodyBytes.size

        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(RES_XML_TYPE.toShort())
        out.putShort(8.toShort())
        out.putInt(totalSize)
        out.put(bodyBytes)

        val patchedBytes = out.array()
        // Round-trip validation: ensure our output parses cleanly before returning
        val verified = inspect(patchedBytes)
        require(permissionsToAdd.all { it in verified.permissions }) {
            "Round-trip verification failed for patched permissions"
        }

        val combinedAddedMeta = stringMetaToAdd + boolMetaToAdd.map { (k, v) -> k to v.toString() }
        return PatchOutput(
            patchedBytes = patchedBytes,
            addedPermissions = permissionsToAdd,
            addedFeatures = featuresToAdd,
            addedMetaData = combinedAddedMeta,
            strippedSplitFlags = actuallyStrippedSplit,
            relaxedVrRequirementCount = relaxedCount,
            addedLauncherCategory = actuallyAddedLauncher,
            softenedVrOnlyMode = actuallySoftenedVrOnly,
            forcedExtractNativeLibs = actuallyForcedExtractNativeLibs,
            addedOpenXrBrokerQueries = needsOpenXrQueries,
            bumpedLegacyTargetSdkFrom = bumpedLegacyTargetSdkFrom,
        )
    }

    private fun isStrictVrRequirementName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("android.hardware.vr.") ||
            lower.startsWith("oculus.") ||
            lower.startsWith("com.oculus.") ||
            lower.startsWith("com.meta.") ||
            lower.startsWith("org.khronos.openxr") ||
            lower.startsWith("com.picovr.") ||
            lower.startsWith("com.htc.vr.") ||
            lower.contains("handtracking") ||
            lower.contains("headtracking") ||
            lower.contains("passthrough")
    }

    private fun writeInt32Le(target: ByteArray, offset: Int, value: Int): Boolean {
        if (offset < 0 || offset + 4 > target.size) return false
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        return true
    }

    private data class RawXmlChunk(
        val type: Int,
        val rawBytes: ByteArray,
        val tagName: String?,
        val attrs: Map<String, String>,
        val extractNativeLibs: Boolean? = null,
        val extractNativeLibsFalseAttrOffset: Int = -1,
        val targetSdkVersion: Int? = null,
        val targetSdkAttrOffset: Int = -1,
        val isSplitRequired: Boolean = false,
        val isSplitRequiredAttrOffset: Int = -1,
        val requiredTrueAttrOffset: Int = -1,
        val valueStringAttrOffset: Int = -1,
    )

    private data class ParsedAxml(
        val strings: List<String>,
        val isUtf8: Boolean,
        val stringPoolFlags: Int,
        val styleCount: Int,
        val rawStyleOffsets: ByteArray,
        val rawStylesData: ByteArray,
        val resourceIds: List<Int>,
        val androidNsUriIndex: Int,
        val xmlChunks: List<RawXmlChunk>,
    )

    private data class EncodedAttr(
        val nsIdx: Int,
        val nameIdx: Int,
        val rawValueIdx: Int,
        val dataType: Int,
        val data: Int,
    )

    private fun collectExistingEntries(parsed: ParsedAxml): InspectInfo {
        val permissions = mutableSetOf<String>()
        val features = mutableSetOf<String>()
        val metaDataNames = mutableSetOf<String>()
        var extractNativeLibs: Boolean? = null
        var targetSdkVersion: Int? = null
        var hasOpenXrBrokerQueries = false
        var isSplitRequired = false
        var hasSplitsMeta = false
        var hasUnityActivity = false
        var hasUnrealActivity = false
        var hasMetaQuestManifest = false
        var strictVrRequirementCount = 0
        var hasVrOnlyModeMeta = false

        var hasAnyLauncherCategory = false
        var hasMainWithVrOrInfoOnly = false
        var inFilter = false
        var inQueries = false
        var fMain = false
        var fLauncher = false
        var fVrOrInfo = false

        for (chunk in parsed.xmlChunks) {
            if (chunk.type == RES_XML_START_ELEMENT_TYPE) {
                if (chunk.tagName == "application" && chunk.extractNativeLibs != null) {
                    extractNativeLibs = chunk.extractNativeLibs
                }
                if (chunk.tagName == "uses-sdk" && chunk.targetSdkVersion != null) {
                    targetSdkVersion = chunk.targetSdkVersion
                }
                if (chunk.tagName == "queries") {
                    inQueries = true
                }
                if (inQueries && chunk.tagName == "provider") {
                    val auth = chunk.attrs["authorities"].orEmpty()
                    if (auth.contains("org.khronos.openxr.runtime_broker")) {
                        hasOpenXrBrokerQueries = true
                    }
                }
                if (chunk.isSplitRequired) {
                    isSplitRequired = true
                }
                if (chunk.tagName == "intent-filter") {
                    inFilter = true
                    fMain = false
                    fLauncher = false
                    fVrOrInfo = false
                }

                val nameVal = chunk.attrs["name"]
                if (nameVal != null) {
                    val lower = nameVal.lowercase()
                    if (lower.startsWith("com.oculus.") ||
                        lower.startsWith("oculus.") ||
                        lower.startsWith("com.meta.xr.") ||
                        lower.startsWith("org.khronos.openxr.")
                    ) {
                        hasMetaQuestManifest = true
                    }

                    when (chunk.tagName) {
                        "uses-permission", "uses-permission-sdk-23" -> permissions.add(nameVal)
                        "uses-feature" -> {
                            features.add(nameVal)
                        }
                        "uses-library" -> {
                            if (chunk.requiredTrueAttrOffset >= 0 && isStrictVrRequirementName(nameVal)) {
                                strictVrRequirementCount++
                            }
                        }
                        "meta-data" -> {
                            metaDataNames.add(nameVal)
                            if (nameVal in SPLIT_META_NAMES_TO_STRIP) {
                                hasSplitsMeta = true
                            }
                            if (lower.startsWith("unity.") || lower.startsWith("unityplayer.")) {
                                hasUnityActivity = true
                            }
                            if (lower.startsWith("com.epicgames.ue4.") || lower.startsWith("com.epicgames.unreal.")) {
                                hasUnrealActivity = true
                            }
                            if (nameVal == "com.samsung.android.vr.application.mode" &&
                                chunk.attrs["value"].equals("vr_only", ignoreCase = true)
                            ) {
                                hasVrOnlyModeMeta = true
                                hasMetaQuestManifest = true
                            }
                        }
                        "activity", "activity-alias" -> {
                            if (nameVal.contains("UnityPlayer", ignoreCase = true)) {
                                hasUnityActivity = true
                            }
                            if (nameVal.contains("epicgames.ue4", ignoreCase = true) ||
                                nameVal.contains("epicgames.unreal", ignoreCase = true) ||
                                nameVal.endsWith(".GameActivity")
                            ) {
                                hasUnrealActivity = true
                            }
                        }
                        "action" -> {
                            if (inFilter && nameVal == ACTION_MAIN) fMain = true
                        }
                        "category" -> {
                            if (nameVal == CATEGORY_LAUNCHER) {
                                hasAnyLauncherCategory = true
                                if (inFilter) fLauncher = true
                            } else if (nameVal == CATEGORY_OCULUS_VR || nameVal == CATEGORY_INFO) {
                                if (inFilter) fVrOrInfo = true
                                if (nameVal == CATEGORY_OCULUS_VR) hasMetaQuestManifest = true
                            }
                        }
                    }
                }
            } else if (chunk.type == RES_XML_END_ELEMENT_TYPE) {
                if (chunk.tagName == "intent-filter" && inFilter) {
                    if (fMain && fVrOrInfo && !fLauncher) {
                        hasMainWithVrOrInfoOnly = true
                    }
                    inFilter = false
                } else if (chunk.tagName == "queries" && inQueries) {
                    inQueries = false
                }
            }
        }

        return InspectInfo(
            permissions = permissions,
            features = features,
            metaDataNames = metaDataNames,
            extractNativeLibs = extractNativeLibs,
            targetSdkVersion = targetSdkVersion,
            hasOpenXrBrokerQueries = hasOpenXrBrokerQueries,
            isSplitRequired = isSplitRequired,
            hasSplitsMeta = hasSplitsMeta,
            hasUnityActivity = hasUnityActivity,
            hasUnrealActivity = hasUnrealActivity,
            hasMetaQuestManifest = hasMetaQuestManifest,
            strictVrRequirementCount = strictVrRequirementCount,
            hasVrOnlyModeMeta = hasVrOnlyModeMeta,
            missingPhoneLauncherCategory = hasMainWithVrOrInfoOnly && !hasAnyLauncherCategory,
        )
    }

    private fun parseAxml(data: ByteArray): ParsedAxml {
        require(data.size >= 8) { "Binary XML file too short" }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.short.toInt() and 0xFFFF
        val fileHeaderSize = buf.short.toInt() and 0xFFFF
        val fileSize = buf.int
        require(fileType == RES_XML_TYPE) { "Not a valid Android binary XML file (type=0x${fileType.toString(16)})" }
        require(fileSize <= data.size) { "Truncated binary XML file" }

        var offset = fileHeaderSize
        var strings: List<String> = emptyList()
        var isUtf8 = false
        var stringPoolFlags = 0
        var styleCount = 0
        var rawStyleOffsets = ByteArray(0)
        var rawStylesData = ByteArray(0)
        val resourceIds = mutableListOf<Int>()
        var androidNsUriIndex = -1
        val xmlChunks = mutableListOf<RawXmlChunk>()

        while (offset + 8 <= fileSize) {
            buf.position(offset)
            val chunkType = buf.short.toInt() and 0xFFFF
            val chunkHeaderSize = buf.short.toInt() and 0xFFFF
            val chunkSize = buf.int
            require(chunkSize >= 8 && offset + chunkSize <= fileSize) {
                "Corrupt AXML chunk at offset $offset (size=$chunkSize)"
            }

            when (chunkType) {
                RES_STRING_POOL_TYPE -> {
                    val strCount = buf.int
                    styleCount = buf.int
                    stringPoolFlags = buf.int
                    val stringsStart = buf.int
                    val stylesStart = buf.int
                    isUtf8 = (stringPoolFlags and UTF8_FLAG) != 0

                    val strOffsets = IntArray(strCount) { buf.int }
                    if (styleCount > 0) {
                        rawStyleOffsets = ByteArray(styleCount * 4)
                        buf.get(rawStyleOffsets)
                    }

                    val dataBase = offset + stringsStart
                    val decoded = ArrayList<String>(strCount)
                    for (i in 0 until strCount) {
                        val strPos = dataBase + strOffsets[i]
                        decoded.add(if (isUtf8) readUtf8String(data, strPos) else readUtf16String(data, strPos))
                    }
                    strings = decoded

                    if (styleCount > 0 && stylesStart > 0) {
                        val absStylesStart = offset + stylesStart
                        val stylesLen = (offset + chunkSize) - absStylesStart
                        if (stylesLen > 0) {
                            rawStylesData = data.copyOfRange(absStylesStart, offset + chunkSize)
                        }
                    }
                }

                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = (chunkSize - chunkHeaderSize) / 4
                    buf.position(offset + chunkHeaderSize)
                    repeat(count) {
                        resourceIds.add(buf.int)
                    }
                }

                else -> {
                    val rawBytes = data.copyOfRange(offset, offset + chunkSize)
                    var tagName: String? = null
                    val attrs = mutableMapOf<String, String>()
                    var extractNativeLibs: Boolean? = null
                    var extractNativeLibsFalseAttrOffset = -1
                    var targetSdkVersion: Int? = null
                    var targetSdkAttrOffset = -1
                    var isSplitRequired = false
                    var isSplitRequiredAttrOffset = -1
                    var requiredTrueAttrOffset = -1
                    var valueStringAttrOffset = -1

                    if (chunkType == RES_XML_START_NAMESPACE_TYPE && chunkSize >= 24) {
                        buf.position(offset + 16)
                        val prefixIdx = buf.int
                        val uriIdx = buf.int
                        if (uriIdx in strings.indices && strings[uriIdx] == ANDROID_NS_URI) {
                            androidNsUriIndex = uriIdx
                        } else if (prefixIdx in strings.indices && strings[prefixIdx] == "android" && uriIdx in strings.indices) {
                            androidNsUriIndex = uriIdx
                        }
                    } else if (chunkType == RES_XML_START_ELEMENT_TYPE && chunkSize >= 36) {
                        buf.position(offset + 20)
                        val nameIdx = buf.int
                        tagName = strings.getOrNull(nameIdx)
                        val attrStart = buf.short.toInt() and 0xFFFF
                        val attrSize = buf.short.toInt() and 0xFFFF
                        val attrCount = buf.short.toInt() and 0xFFFF
                        val firstAttrPos = offset + chunkHeaderSize + attrStart
                        for (i in 0 until attrCount) {
                            val aPos = firstAttrPos + i * attrSize
                            if (aPos + 20 > offset + chunkSize) break
                            buf.position(aPos)
                            /* ns */ buf.int
                            val aNameIdx = buf.int
                            val aRawValueIdx = buf.int
                            /* tvSize */ buf.short
                            /* res0 */ buf.get()
                            val tvType = buf.get().toInt() and 0xFF
                            val tvData = buf.int

                            val aResId = resourceIds.getOrNull(aNameIdx) ?: 0
                            val rawAttrName = strings.getOrNull(aNameIdx).orEmpty()
                            val aVal = when {
                                aRawValueIdx in strings.indices -> strings[aRawValueIdx]
                                tvType == TYPE_STRING && tvData in strings.indices -> strings[tvData]
                                else -> tvData.toString()
                            }

                            if (rawAttrName.isNotEmpty()) {
                                attrs[rawAttrName] = aVal
                            }
                            when (aResId) {
                                ATTR_RES_NAME -> attrs["name"] = aVal
                                ATTR_RES_AUTHORITIES -> attrs["authorities"] = aVal
                                ATTR_RES_VALUE -> {
                                    attrs["value"] = aVal
                                    if (tvType == TYPE_STRING) {
                                        valueStringAttrOffset = aPos - offset
                                    }
                                }
                                ATTR_RES_TARGET_SDK_VERSION -> {
                                    if (tvType == TYPE_INT_DEC || tvType == TYPE_INT_HEX) {
                                        targetSdkVersion = tvData
                                        targetSdkAttrOffset = aPos - offset
                                    }
                                }
                                ATTR_RES_REQUIRED -> {
                                    if (tvType == TYPE_INT_BOOLEAN && tvData != 0) {
                                        requiredTrueAttrOffset = aPos - offset
                                    }
                                }
                                ATTR_RES_EXTRACT_NATIVE_LIBS -> {
                                    if (tvType == TYPE_INT_BOOLEAN) {
                                        extractNativeLibs = tvData != 0
                                        if (tvData == 0) {
                                            extractNativeLibsFalseAttrOffset = aPos - offset
                                        }
                                    }
                                }
                                ATTR_RES_IS_SPLIT_REQUIRED -> {
                                    if (tvType == TYPE_INT_BOOLEAN && tvData != 0) {
                                        isSplitRequired = true
                                        isSplitRequiredAttrOffset = aPos - offset
                                    }
                                }
                            }
                        }
                    } else if (chunkType == RES_XML_END_ELEMENT_TYPE && chunkSize >= 24) {
                        buf.position(offset + 20)
                        val nameIdx = buf.int
                        tagName = strings.getOrNull(nameIdx)
                    }

                    xmlChunks.add(
                        RawXmlChunk(
                            type = chunkType,
                            rawBytes = rawBytes,
                            tagName = tagName,
                            attrs = attrs,
                            extractNativeLibs = extractNativeLibs,
                            extractNativeLibsFalseAttrOffset = extractNativeLibsFalseAttrOffset,
                            targetSdkVersion = targetSdkVersion,
                            targetSdkAttrOffset = targetSdkAttrOffset,
                            isSplitRequired = isSplitRequired,
                            isSplitRequiredAttrOffset = isSplitRequiredAttrOffset,
                            requiredTrueAttrOffset = requiredTrueAttrOffset,
                            valueStringAttrOffset = valueStringAttrOffset,
                        )
                    )
                }
            }

            offset += chunkSize
        }

        return ParsedAxml(
            strings = strings,
            isUtf8 = isUtf8,
            stringPoolFlags = stringPoolFlags,
            styleCount = styleCount,
            rawStyleOffsets = rawStyleOffsets,
            rawStylesData = rawStylesData,
            resourceIds = resourceIds,
            androidNsUriIndex = androidNsUriIndex,
            xmlChunks = xmlChunks,
        )
    }

    private fun readUtf8String(data: ByteArray, pos: Int): String {
        var p = pos
        val charLenByte = data[p++].toInt() and 0xFF
        if ((charLenByte and 0x80) != 0) p++
        var byteLen = data[p++].toInt() and 0xFF
        if ((byteLen and 0x80) != 0) {
            byteLen = ((byteLen and 0x7F) shl 8) or (data[p++].toInt() and 0xFF)
        }
        return String(data, p, byteLen, StandardCharsets.UTF_8)
    }

    private fun readUtf16String(data: ByteArray, pos: Int): String {
        var p = pos
        var len = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
        p += 2
        if ((len and 0x8000) != 0) {
            val low = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
            p += 2
            len = ((len and 0x7FFF) shl 16) or low
        }
        return String(data, p, len * 2, StandardCharsets.UTF_16LE)
    }

    private fun encodeStringPool(
        strings: List<String>,
        isUtf8: Boolean,
        originalFlags: Int,
        styleCount: Int,
        rawStyleOffsets: ByteArray,
        rawStylesData: ByteArray,
    ): ByteArray {
        val offsets = IntArray(strings.size)
        val stringData = ByteArrayOutputStream()

        for (i in strings.indices) {
            offsets[i] = stringData.size()
            val s = strings[i]
            if (isUtf8) {
                val utf8Bytes = s.toByteArray(StandardCharsets.UTF_8)
                writeUtf8Len(stringData, s.length)
                writeUtf8Len(stringData, utf8Bytes.size)
                stringData.write(utf8Bytes)
                stringData.write(0)
            } else {
                val utf16Bytes = s.toByteArray(StandardCharsets.UTF_16LE)
                writeUtf16Len(stringData, s.length)
                stringData.write(utf16Bytes)
                stringData.write(0)
                stringData.write(0)
            }
        }
        while (stringData.size() % 4 != 0) {
            stringData.write(0)
        }
        val paddedStringBytes = stringData.toByteArray()

        val headerSize = 28
        val stringsStart = headerSize + strings.size * 4 + rawStyleOffsets.size
        val stylesStart = if (styleCount > 0 && rawStylesData.isNotEmpty()) {
            stringsStart + paddedStringBytes.size
        } else {
            0
        }
        var totalSize = stringsStart + paddedStringBytes.size + rawStylesData.size
        val trailingPad = (4 - (totalSize % 4)) % 4
        totalSize += trailingPad

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(RES_STRING_POOL_TYPE.toShort())
        buf.putShort(headerSize.toShort())
        buf.putInt(totalSize)
        buf.putInt(strings.size)
        buf.putInt(styleCount)
        buf.putInt(originalFlags)
        buf.putInt(stringsStart)
        buf.putInt(stylesStart)
        for (o in offsets) buf.putInt(o)
        buf.put(rawStyleOffsets)
        buf.put(paddedStringBytes)
        buf.put(rawStylesData)
        repeat(trailingPad) { buf.put(0) }
        return buf.array()
    }

    private fun writeUtf8Len(out: ByteArrayOutputStream, len: Int) {
        if (len > 0x7F) {
            out.write(((len shr 8) and 0x7F) or 0x80)
            out.write(len and 0xFF)
        } else {
            out.write(len)
        }
    }

    private fun writeUtf16Len(out: ByteArrayOutputStream, len: Int) {
        if (len > 0x7FFF) {
            val high = ((len shr 16) and 0x7FFF) or 0x8000
            val low = len and 0xFFFF
            out.write(high and 0xFF)
            out.write((high shr 8) and 0xFF)
            out.write(low and 0xFF)
            out.write((low shr 8) and 0xFF)
        } else {
            out.write(len and 0xFF)
            out.write((len shr 8) and 0xFF)
        }
    }

    private fun encodeResourceMap(resIds: List<Int>): ByteArray {
        val chunkSize = 8 + resIds.size * 4
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(RES_XML_RESOURCE_MAP_TYPE.toShort())
        buf.putShort(8.toShort())
        buf.putInt(chunkSize)
        for (id in resIds) buf.putInt(id)
        return buf.array()
    }

    private fun buildStartElement(tagNameIdx: Int, attributes: List<EncodedAttr>): ByteArray {
        val chunkSize = 36 + attributes.size * 20
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(RES_XML_START_ELEMENT_TYPE.toShort())
        buf.putShort(16.toShort()) // headerSize
        buf.putInt(chunkSize)
        buf.putInt(0) // lineNumber
        buf.putInt(-1) // comment
        buf.putInt(-1) // ns
        buf.putInt(tagNameIdx) // name
        buf.putShort(20.toShort()) // attributeStart
        buf.putShort(20.toShort()) // attributeSize
        buf.putShort(attributes.size.toShort()) // attributeCount
        buf.putShort(0.toShort()) // idIndex
        buf.putShort(0.toShort()) // classIndex
        buf.putShort(0.toShort()) // styleIndex

        for (attr in attributes) {
            buf.putInt(attr.nsIdx)
            buf.putInt(attr.nameIdx)
            buf.putInt(attr.rawValueIdx)
            buf.putShort(8.toShort()) // Res_value.size
            buf.put(0.toByte()) // res0
            buf.put(attr.dataType.toByte())
            buf.putInt(attr.data)
        }
        return buf.array()
    }

    private fun buildEndElement(tagNameIdx: Int): ByteArray {
        val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(RES_XML_END_ELEMENT_TYPE.toShort())
        buf.putShort(16.toShort()) // headerSize
        buf.putInt(24) // chunkSize
        buf.putInt(0) // lineNumber
        buf.putInt(-1) // comment
        buf.putInt(-1) // ns
        buf.putInt(tagNameIdx)
        return buf.array()
    }
}
