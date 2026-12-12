package com.example.patcher

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * In-place ELF32 / ELF64 DT_SONAME patcher.
 *
 * Renames a shared library's `DT_SONAME` string inside `.dynstr` with an equal-length replacement
 * (e.g. `"libopenxr_loader.so"` -> `"libopenxr_orignl.so"`, both 19 bytes) without changing file
 * size, section offsets, or symbol tables. This prevents Android's Bionic linker from matching an
 * already-loaded `libopenxr_loader.so` SONAME when our hybrid loader dlopens the preserved original.
 */
object ElfSonamePatcher {

    private const val ELF_CLASS_32 = 1
    private const val ELF_CLASS_64 = 2
    private const val ELF_DATA_LSB = 1
    private const val SHT_DYNAMIC = 6
    private const val DT_NULL = 0L
    private const val DT_SONAME = 14L

    fun patchSonameInPlace(
        elfBytes: ByteArray,
        oldSoname: String,
        newSoname: String,
    ): Pair<ByteArray, Boolean> {
        val oldBytes = oldSoname.toByteArray(StandardCharsets.US_ASCII)
        val newBytes = newSoname.toByteArray(StandardCharsets.US_ASCII)
        require(oldBytes.size == newBytes.size) {
            "In-place ELF DT_SONAME patch requires identical byte lengths (${oldBytes.size} vs ${newBytes.size})"
        }
        if (elfBytes.size < 64) return elfBytes to false
        if (elfBytes[0] != 0x7F.toByte() ||
            elfBytes[1] != 'E'.code.toByte() ||
            elfBytes[2] != 'L'.code.toByte() ||
            elfBytes[3] != 'F'.code.toByte()
        ) {
            return elfBytes to false
        }
        val eiClass = elfBytes[4].toInt() and 0xFF
        val eiData = elfBytes[5].toInt() and 0xFF
        if (eiData != ELF_DATA_LSB) return elfBytes to false

        val buf = ByteBuffer.wrap(elfBytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = elfBytes.copyOf()

        return when (eiClass) {
            ELF_CLASS_64 -> patchElf64(buf, out, oldBytes, newBytes)
            ELF_CLASS_32 -> patchElf32(buf, out, oldBytes, newBytes)
            else -> elfBytes to false
        }
    }

    private fun patchElf64(
        buf: ByteBuffer,
        out: ByteArray,
        oldBytes: ByteArray,
        newBytes: ByteArray,
    ): Pair<ByteArray, Boolean> {
        val shoff = buf.getLong(40)
        val shentsize = buf.getShort(58).toInt() and 0xFFFF
        val shnum = buf.getShort(60).toInt() and 0xFFFF
        if (shoff <= 0 || shentsize < 64 || shnum <= 0) return out to false
        if (shoff + shnum.toLong() * shentsize > out.size) return out to false

        for (i in 0 until shnum) {
            val secOff = (shoff + i.toLong() * shentsize).toInt()
            val shType = buf.getInt(secOff + 4)
            if (shType != SHT_DYNAMIC) continue

            val dynOff = buf.getLong(secOff + 24)
            val dynSize = buf.getLong(secOff + 32)
            val dynstrIdx = buf.getInt(secOff + 40)
            if (dynstrIdx !in 0 until shnum) continue

            val strSecOff = (shoff + dynstrIdx.toLong() * shentsize).toInt()
            val strOff = buf.getLong(strSecOff + 24)
            val strSize = buf.getLong(strSecOff + 32)
            if (dynOff < 0 || dynOff + dynSize > out.size || strOff < 0 || strOff + strSize > out.size) continue

            var pos = dynOff
            while (pos + 16 <= dynOff + dynSize) {
                val tag = buf.getLong(pos.toInt())
                val value = buf.getLong(pos.toInt() + 8)
                if (tag == DT_NULL) break
                if (tag == DT_SONAME) {
                    val targetOff = (strOff + value).toInt()
                    if (matchesNullTerminated(out, targetOff, oldBytes)) {
                        System.arraycopy(newBytes, 0, out, targetOff, newBytes.size)
                        return out to true
                    }
                }
                pos += 16
            }
        }
        return out to false
    }

    private fun patchElf32(
        buf: ByteBuffer,
        out: ByteArray,
        oldBytes: ByteArray,
        newBytes: ByteArray,
    ): Pair<ByteArray, Boolean> {
        val shoff = buf.getInt(32).toLong() and 0xFFFFFFFFL
        val shentsize = buf.getShort(46).toInt() and 0xFFFF
        val shnum = buf.getShort(48).toInt() and 0xFFFF
        if (shoff <= 0 || shentsize < 40 || shnum <= 0) return out to false
        if (shoff + shnum.toLong() * shentsize > out.size) return out to false

        for (i in 0 until shnum) {
            val secOff = (shoff + i.toLong() * shentsize).toInt()
            val shType = buf.getInt(secOff + 4)
            if (shType != SHT_DYNAMIC) continue

            val dynOff = buf.getInt(secOff + 16).toLong() and 0xFFFFFFFFL
            val dynSize = buf.getInt(secOff + 20).toLong() and 0xFFFFFFFFL
            val dynstrIdx = buf.getInt(secOff + 24)
            if (dynstrIdx !in 0 until shnum) continue

            val strSecOff = (shoff + dynstrIdx.toLong() * shentsize).toInt()
            val strOff = buf.getInt(strSecOff + 16).toLong() and 0xFFFFFFFFL
            val strSize = buf.getInt(strSecOff + 20).toLong() and 0xFFFFFFFFL
            if (dynOff < 0 || dynOff + dynSize > out.size || strOff < 0 || strOff + strSize > out.size) continue

            var pos = dynOff
            while (pos + 8 <= dynOff + dynSize) {
                val tag = buf.getInt(pos.toInt()).toLong() and 0xFFFFFFFFL
                val value = buf.getInt(pos.toInt() + 4).toLong() and 0xFFFFFFFFL
                if (tag == DT_NULL) break
                if (tag == DT_SONAME) {
                    val targetOff = (strOff + value).toInt()
                    if (matchesNullTerminated(out, targetOff, oldBytes)) {
                        System.arraycopy(newBytes, 0, out, targetOff, newBytes.size)
                        return out to true
                    }
                }
                pos += 8
            }
        }
        return out to false
    }

    private fun matchesNullTerminated(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
        if (offset < 0 || offset + expected.size >= data.size) return false
        for (i in expected.indices) {
            if (data[offset + i] != expected[i]) return false
        }
        return data[offset + expected.size] == 0.toByte()
    }
}
