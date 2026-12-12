package com.example.patcher

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin Android Binary XML (AXML) parser and surgical patcher.
 *
 * Modifies compiled AndroidManifest.xml files directly by appending new strings to the
 * StringPool (without re-indexing existing strings), expanding the Resource ID map only
 * when needed, and inserting properly sorted <uses-permission>, <uses-feature>, and
 * <meta-data> elements into the binary XML chunk stream.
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
    private const val ATTR_RES_VALUE = 0x01010024
    private const val ATTR_RES_REQUIRED = 0x0101028e

    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_BOOLEAN = 0x12

    private const val ANDROID_NS_URI = "http://schemas.android.com/apk/res/android"

    data class PatchRequest(
        val permissions: List<String>,
        val optionalFeatures: List<String>,
        val metaData: List<Pair<String, String>>,
    )

    data class PatchOutput(
        val patchedBytes: ByteArray,
        val addedPermissions: List<String>,
        val addedFeatures: List<String>,
        val addedMetaData: List<Pair<String, String>>,
    )

    data class InspectInfo(
        val permissions: Set<String>,
        val features: Set<String>,
        val metaDataNames: Set<String>,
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
        val metaDataToAdd = request.metaData.distinctBy { it.first }.filterNot { it.first in existing.metaDataNames }

        if (permissionsToAdd.isEmpty() && featuresToAdd.isEmpty() && metaDataToAdd.isEmpty()) {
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
            // Append attribute name string at the end and expand resIds so resIds[newIdx] = resId
            // without shifting any existing string pool indices.
            val newIdx = strings.size
            strings.add(attrName)
            while (resIds.size < newIdx) {
                resIds.add(0)
            }
            resIds.add(resId)
            return newIdx
        }

        val androidNsIdx = parsed.androidNsUriIndex.takeIf { it >= 0 } ?: ensureString(ANDROID_NS_URI)
        val nameAttrIdx = ensureAttrResource("name", ATTR_RES_NAME)
        val valueAttrIdx = if (metaDataToAdd.isNotEmpty()) {
            ensureAttrResource("value", ATTR_RES_VALUE)
        } else {
            -1
        }
        val requiredAttrIdx = if (featuresToAdd.isNotEmpty()) {
            ensureAttrResource("required", ATTR_RES_REQUIRED)
        } else {
            -1
        }

        val usesPermissionTagIdx = if (permissionsToAdd.isNotEmpty()) ensureString("uses-permission") else -1
        val usesFeatureTagIdx = if (featuresToAdd.isNotEmpty()) ensureString("uses-feature") else -1
        val metaDataTagIdx = if (metaDataToAdd.isNotEmpty()) ensureString("meta-data") else -1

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

        val applicationInsertChunks = mutableListOf<ByteArray>()
        for ((key, value) in metaDataToAdd) {
            val keyStrIdx = ensureString(key)
            val valStrIdx = ensureString(value)
            // Attributes sorted by Android resource ID ascending: name (0x01010003) < value (0x01010024)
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

        // Locate <application> start and </application> end chunk indices
        var applicationStartIdx = -1
        var applicationEndIdx = -1
        var manifestEndIdx = -1
        parsed.xmlChunks.forEachIndexed { idx, chunk ->
            if (chunk.type == RES_XML_START_ELEMENT_TYPE && chunk.tagName == "application" && applicationStartIdx < 0) {
                applicationStartIdx = idx
            } else if (chunk.type == RES_XML_END_ELEMENT_TYPE && chunk.tagName == "application") {
                applicationEndIdx = idx
            } else if (chunk.type == RES_XML_END_ELEMENT_TYPE && chunk.tagName == "manifest") {
                manifestEndIdx = idx
            }
        }

        require(applicationStartIdx >= 0 && applicationEndIdx > applicationStartIdx) {
            "Could not locate <application> element inside binary AndroidManifest.xml"
        }

        // Reassemble XML chunks with insertions
        val finalXmlChunks = mutableListOf<ByteArray>()
        parsed.xmlChunks.forEachIndexed { idx, chunk ->
            if (idx == applicationStartIdx && manifestInsertChunks.isNotEmpty()) {
                finalXmlChunks.addAll(manifestInsertChunks)
            }
            if (idx == applicationEndIdx && applicationInsertChunks.isNotEmpty()) {
                finalXmlChunks.addAll(applicationInsertChunks)
            }
            finalXmlChunks.add(chunk.rawBytes)
        }
        if (manifestEndIdx < 0 && applicationStartIdx < 0) {
            error("Invalid AndroidManifest.xml structure")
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

        return PatchOutput(
            patchedBytes = patchedBytes,
            addedPermissions = permissionsToAdd,
            addedFeatures = featuresToAdd,
            addedMetaData = metaDataToAdd,
        )
    }

    private data class RawXmlChunk(
        val type: Int,
        val rawBytes: ByteArray,
        val tagName: String?,
        val attrs: Map<String, String>,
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
        for (chunk in parsed.xmlChunks) {
            if (chunk.type == RES_XML_START_ELEMENT_TYPE) {
                val nameVal = chunk.attrs["name"] ?: continue
                when (chunk.tagName) {
                    "uses-permission", "uses-permission-sdk-23" -> permissions.add(nameVal)
                    "uses-feature" -> features.add(nameVal)
                    "meta-data" -> metaDataNames.add(nameVal)
                }
            }
        }
        return InspectInfo(permissions, features, metaDataNames)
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
                            val aName = strings.getOrNull(aNameIdx) ?: continue
                            val aVal = when {
                                aRawValueIdx in strings.indices -> strings[aRawValueIdx]
                                tvType == TYPE_STRING && tvData in strings.indices -> strings[tvData]
                                else -> tvData.toString()
                            }
                            attrs[aName] = aVal
                        }
                    } else if (chunkType == RES_XML_END_ELEMENT_TYPE && chunkSize >= 24) {
                        buf.position(offset + 20)
                        val nameIdx = buf.int
                        tagName = strings.getOrNull(nameIdx)
                    }

                    xmlChunks.add(RawXmlChunk(chunkType, rawBytes, tagName, attrs))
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
        // Pad string data to 4-byte boundary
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
