package com.example.patcher

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Pure-Kotlin streaming Android APK Zipaligner + APK Signature Scheme v1 (JAR) & v2 ("APK Sig Block 42") signer.
 *
 * Streams entries in 64KB chunks directly from the source ZipFile without loading the APK into RAM,
 * supporting arbitrarily large game/app APKs without OutOfMemoryError while maintaining exact
 * 4-byte (resources.arsc) and 16KB (native .so) zipalign boundaries.
 */
object ApkSigner {

    private const val APK_SIG_BLOCK_V2_ID = 0x7109871a
    private const val SIG_ALGO_RSA_PKCS1_V1_5_SHA256 = 0x0103
    private const val CHUNK_SIZE = 1024 * 1024 // 1 MiB
    private const val IO_BUFFER_SIZE = 64 * 1024
    private const val IN_MEMORY_DEFLATE_LIMIT = 2 * 1024 * 1024 // 2 MiB spill threshold
    private val APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(StandardCharsets.US_ASCII)
    private const val EOCD_SIGNATURE = 0x06054b50
    private const val LOCAL_FILE_HEADER_SIG = 0x04034b50
    private const val CENTRAL_DIR_HEADER_SIG = 0x02014b50

    // Fixed DOS date/time: 2025-01-01 00:00:00 (valid post-1980 DOS epoch, no extended timestamp needed)
    private const val DOS_TIME = 0x0000
    private const val DOS_DATE = ((2025 - 1980) shl 9) or (1 shl 5) or 1

    data class SigningIdentity(
        val privateKey: PrivateKey,
        val publicKey: PublicKey,
        val certDer: ByteArray,
        val sha256Fingerprint: String,
    )

    data class ZipInputEntry(
        val name: String,
        val bytes: ByteArray,
        val stored: Boolean,
        val alignment: Int = if (name.endsWith(".so")) 16384 else 4,
    )

    sealed class ApkEntrySource {
        abstract val name: String
        abstract val stored: Boolean
        abstract val alignment: Int

        data class Memory(
            override val name: String,
            val bytes: ByteArray,
            override val stored: Boolean,
            override val alignment: Int = if (name.endsWith(".so")) 16384 else 4,
        ) : ApkEntrySource()

        data class FromZip(
            override val name: String,
            val zipEntry: ZipEntry,
            override val stored: Boolean,
            override val alignment: Int = if (name.endsWith(".so")) 16384 else 4,
            val zipFile: ZipFile? = null,
        ) : ApkEntrySource()
    }

    fun loadOrCreateIdentity(keystoreDir: File): SigningIdentity {
        keystoreDir.mkdirs()
        val privFile = File(keystoreDir, "xr_patcher_rsa.pkcs8")
        val pubFile = File(keystoreDir, "xr_patcher_rsa.x509pub")
        val certFile = File(keystoreDir, "xr_patcher_cert.der")

        if (privFile.exists() && pubFile.exists() && certFile.exists()) {
            val kf = KeyFactory.getInstance("RSA")
            val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
            val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
            val certDer = certFile.readBytes()
            return SigningIdentity(priv, pub, certDer, computeSha256Fingerprint(certDer))
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()
        val certDer = buildSelfSignedX509Cert(keyPair)

        val cf = CertificateFactory.getInstance("X.509")
        val parsed = cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        parsed.verify(keyPair.public)

        privFile.writeBytes(keyPair.private.encoded)
        pubFile.writeBytes(keyPair.public.encoded)
        certFile.writeBytes(certDer)

        return SigningIdentity(
            privateKey = keyPair.private,
            publicKey = keyPair.public,
            certDer = certDer,
            sha256Fingerprint = computeSha256Fingerprint(certDer),
        )
    }

    /**
     * Convenience wrapper for in-memory entry lists (used in unit tests).
     */
    fun buildAlignedAndSignedApk(
        entries: List<ZipInputEntry>,
        outputApk: File,
        identity: SigningIdentity,
    ) {
        val sources = entries.map {
            ApkEntrySource.Memory(
                name = it.name,
                bytes = it.bytes,
                stored = it.stored,
                alignment = it.alignment,
            )
        }
        buildAlignedAndSignedApkStreaming(
            sourceZip = null,
            entries = sources,
            outputApk = outputApk,
            identity = identity,
        )
    }

    /**
     * Streams all entries directly from [sourceZip] (and optional per-entry split ZipFiles),
     * writes a strictly aligned v1-signed ZIP, and appends an APK Signature Scheme v2 block.
     */
    fun buildAlignedAndSignedApkStreaming(
        sourceZip: ZipFile?,
        entries: List<ApkEntrySource>,
        outputApk: File,
        identity: SigningIdentity,
        onProgress: ((processed: Int, total: Int) -> Unit)? = null,
    ) {
        val tempZip = File(outputApk.parentFile, "${outputApk.name}.v1tmp")
        val scratchFile = File(outputApk.parentFile, "${outputApk.name}.scratch.tmp")
        try {
            writeAlignedV1SignedZipStreaming(
                sourceZip = sourceZip,
                entries = entries,
                destZip = tempZip,
                scratchFile = scratchFile,
                identity = identity,
                onProgress = onProgress,
            )
            applyApkSignatureSchemeV2(tempZip, outputApk, identity)
        } finally {
            tempZip.delete()
            scratchFile.delete()
        }
    }

    fun hasApkSignatureSchemeV2Block(apkFile: File): Boolean {
        if (!apkFile.exists() || apkFile.length() < 64) return false
        return try {
            RandomAccessFile(apkFile, "r").use { raf ->
                val eocdOffset = findEocdOffset(raf) ?: return false
                raf.seek(eocdOffset + 16)
                val cdOffset = readUInt32Le(raf)
                if (cdOffset < 24) return false
                raf.seek(cdOffset - 16)
                val magic = ByteArray(16)
                raf.readFully(magic)
                magic.contentEquals(APK_SIG_BLOCK_MAGIC)
            }
        } catch (_: Exception) {
            false
        }
    }

    private data class WrittenCentralRecord(
        val nameBytes: ByteArray,
        val method: Int,
        val crc32: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
    )

    private fun wrapJarHeaderLine(key: String, value: String): String {
        val full = "$key: $value"
        val utf8 = full.toByteArray(StandardCharsets.UTF_8)
        if (utf8.size <= 70) return "$full\r\n"

        // RFC / JAR Manifest spec: max 72 bytes per line including CRLF; continuations start with single space
        val sb = StringBuilder(full.length + 16)
        var lineByteCount = 0
        for (ch in full) {
            val chBytes = ch.toString().toByteArray(StandardCharsets.UTF_8).size
            val limit = if (sb.isEmpty()) 70 else 70
            if (lineByteCount + chBytes > limit && lineByteCount > 0) {
                sb.append("\r\n ")
                lineByteCount = 1
            }
            sb.append(ch)
            lineByteCount += chBytes
        }
        sb.append("\r\n")
        return sb.toString()
    }

    private fun writeAlignedV1SignedZipStreaming(
        sourceZip: ZipFile?,
        entries: List<ApkEntrySource>,
        destZip: File,
        scratchFile: File,
        identity: SigningIdentity,
        onProgress: ((processed: Int, total: Int) -> Unit)?,
    ) {
        val sha256 = MessageDigest.getInstance("SHA-256")
        val manifestSb = StringBuilder()
        manifestSb.append("Manifest-Version: 1.0\r\n")
        manifestSb.append("Created-By: XR Patcher Signer 1.0\r\n\r\n")
        val sfSections = StringBuilder()

        val centralRecords = ArrayList<WrittenCentralRecord>(entries.size + 3)
        val ioBuf = ByteArray(IO_BUFFER_SIZE)
        val deflateBuf = ByteArray(IO_BUFFER_SIZE)

        destZip.outputStream().buffered(IO_BUFFER_SIZE).use { rawOut ->
            val out = CountingOutputStream(rawOut)

            fun writeLocalHeader(
                nameBytes: ByteArray,
                method: Int,
                crc32: Long,
                compressedSize: Long,
                uncompressedSize: Long,
                localExtra: ByteArray,
            ): Long {
                val localHeaderOffset = out.bytesWritten
                val lfh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(LOCAL_FILE_HEADER_SIG)
                    putShort(20.toShort()) // version needed: 2.0
                    putShort(0x0800.toShort()) // UTF-8 filename flag (bit 11)
                    putShort(method.toShort())
                    putShort(DOS_TIME.toShort())
                    putShort(DOS_DATE.toShort())
                    putInt(crc32.toInt())
                    putInt(compressedSize.toInt())
                    putInt(uncompressedSize.toInt())
                    putShort(nameBytes.size.toShort())
                    putShort(localExtra.size.toShort())
                }.array()

                out.write(lfh)
                out.write(nameBytes)
                if (localExtra.isNotEmpty()) out.write(localExtra)
                return localHeaderOffset
            }

            fun computeAlignPadding(localHeaderOffset: Long, nameLen: Int, alignment: Int): ByteArray {
                val align = alignment.coerceAtLeast(4)
                val dataStartWithoutExtra = localHeaderOffset + 30L + nameLen.toLong()
                val rem = (dataStartWithoutExtra % align).toInt()
                val pad = if (rem == 0) 0 else (align - rem)
                return if (pad > 0) ByteArray(pad) else ByteArray(0)
            }

            fun recordDigest(entryName: String, digestBytes: ByteArray) {
                val digestB64 = encodeBase64(digestBytes)
                val nameLine = wrapJarHeaderLine("Name", entryName)
                val manifestSection = "${nameLine}SHA-256-Digest: $digestB64\r\n\r\n"
                manifestSb.append(manifestSection)

                sha256.reset()
                val sectionDigestB64 = encodeBase64(
                    sha256.digest(manifestSection.toByteArray(StandardCharsets.UTF_8))
                )
                sfSections.append("${nameLine}SHA-256-Digest: $sectionDigestB64\r\n\r\n")
            }

            fun writeMemoryEntry(
                name: String,
                bytes: ByteArray,
                stored: Boolean,
                alignment: Int,
                includeInManifest: Boolean,
            ) {
                val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
                val crc = CRC32().apply { update(bytes) }.value
                val uncompressedSize = bytes.size.toLong()
                val method: Int
                val payload: ByteArray
                val localExtra: ByteArray

                if (stored) {
                    method = 0
                    payload = bytes
                    localExtra = computeAlignPadding(out.bytesWritten, nameBytes.size, alignment)
                } else {
                    method = 8
                    payload = deflateRaw(bytes)
                    localExtra = ByteArray(0)
                }

                val lfhOffset = writeLocalHeader(
                    nameBytes = nameBytes,
                    method = method,
                    crc32 = crc,
                    compressedSize = payload.size.toLong(),
                    uncompressedSize = uncompressedSize,
                    localExtra = localExtra,
                )
                out.write(payload)

                centralRecords.add(
                    WrittenCentralRecord(
                        nameBytes = nameBytes,
                        method = method,
                        crc32 = crc,
                        compressedSize = payload.size.toLong(),
                        uncompressedSize = uncompressedSize,
                        localHeaderOffset = lfhOffset,
                    )
                )

                if (includeInManifest) {
                    sha256.reset()
                    recordDigest(name, sha256.digest(bytes))
                }
            }

            fun streamStoredZipEntry(zip: ZipFile, entry: ApkEntrySource.FromZip) {
                val nameBytes = entry.name.toByteArray(StandardCharsets.UTF_8)
                val ze = entry.zipEntry
                val knownSize = ze.size
                val knownCrc = ze.crc

                // Fast single-pass streaming only when source entry was already STORED with valid size & CRC
                if (ze.method == ZipEntry.STORED && knownSize >= 0L && knownCrc >= 0L) {
                    val localExtra = computeAlignPadding(out.bytesWritten, nameBytes.size, entry.alignment)
                    val lfhOffset = writeLocalHeader(
                        nameBytes = nameBytes,
                        method = 0,
                        crc32 = knownCrc,
                        compressedSize = knownSize,
                        uncompressedSize = knownSize,
                        localExtra = localExtra,
                    )

                    sha256.reset()
                    var bytesCopied = 0L
                    zip.getInputStream(ze).use { input ->
                        while (true) {
                            val read = input.read(ioBuf)
                            if (read <= 0) break
                            out.write(ioBuf, 0, read)
                            sha256.update(ioBuf, 0, read)
                            bytesCopied += read
                        }
                    }
                    require(bytesCopied == knownSize) {
                        "Entry '${entry.name}' size mismatch ($bytesCopied vs $knownSize)"
                    }

                    centralRecords.add(
                        WrittenCentralRecord(
                            nameBytes = nameBytes,
                            method = 0,
                            crc32 = knownCrc,
                            compressedSize = bytesCopied,
                            uncompressedSize = bytesCopied,
                            localHeaderOffset = lfhOffset,
                        )
                    )
                    recordDigest(entry.name, sha256.digest())
                } else {
                    // Safe measurement pass via scratchFile (handles DEFLATED -> STORED conversions like .so or resources.arsc)
                    sha256.reset()
                    val crc = CRC32()
                    var totalBytes = 0L
                    FileOutputStream(scratchFile).buffered(IO_BUFFER_SIZE).use { scratchOut ->
                        zip.getInputStream(ze).use { input ->
                            while (true) {
                                val read = input.read(ioBuf)
                                if (read <= 0) break
                                scratchOut.write(ioBuf, 0, read)
                                crc.update(ioBuf, 0, read)
                                sha256.update(ioBuf, 0, read)
                                totalBytes += read
                            }
                        }
                    }
                    val digest = sha256.digest()
                    val localExtra = computeAlignPadding(out.bytesWritten, nameBytes.size, entry.alignment)
                    val lfhOffset = writeLocalHeader(
                        nameBytes = nameBytes,
                        method = 0,
                        crc32 = crc.value,
                        compressedSize = totalBytes,
                        uncompressedSize = totalBytes,
                        localExtra = localExtra,
                    )
                    FileInputStream(scratchFile).buffered(IO_BUFFER_SIZE).use { scratchIn ->
                        while (true) {
                            val read = scratchIn.read(ioBuf)
                            if (read <= 0) break
                            out.write(ioBuf, 0, read)
                        }
                    }
                    scratchFile.delete()
                    centralRecords.add(
                        WrittenCentralRecord(
                            nameBytes = nameBytes,
                            method = 0,
                            crc32 = crc.value,
                            compressedSize = totalBytes,
                            uncompressedSize = totalBytes,
                            localHeaderOffset = lfhOffset,
                        )
                    )
                    recordDigest(entry.name, digest)
                }
            }

            fun streamDeflatedZipEntry(zip: ZipFile, entry: ApkEntrySource.FromZip) {
                val nameBytes = entry.name.toByteArray(StandardCharsets.UTF_8)
                val ze = entry.zipEntry
                sha256.reset()
                val crc = CRC32()
                var uncompressedSize = 0L
                var compressedSize = 0L

                // Use fast deflate for large (>4 MiB) game blobs so 200MB+ Unity/Unreal APKs stay snappy
                val level = if (ze.size > 4L * 1024L * 1024L) Deflater.BEST_SPEED else Deflater.DEFAULT_COMPRESSION
                val deflater = Deflater(level, true)
                var memOut: ByteArrayOutputStream? = ByteArrayOutputStream(8192)
                var fileOut: OutputStream? = null

                fun emitCompressed(buf: ByteArray, len: Int) {
                    compressedSize += len
                    val m = memOut
                    if (m != null) {
                        if (m.size() + len <= IN_MEMORY_DEFLATE_LIMIT) {
                            m.write(buf, 0, len)
                            return
                        }
                        val fOut = FileOutputStream(scratchFile).buffered(IO_BUFFER_SIZE)
                        m.writeTo(fOut)
                        memOut = null
                        fileOut = fOut
                    }
                    fileOut?.write(buf, 0, len)
                }

                try {
                    zip.getInputStream(ze).use { input ->
                        while (true) {
                            val read = input.read(ioBuf)
                            if (read <= 0) break
                            uncompressedSize += read
                            crc.update(ioBuf, 0, read)
                            sha256.update(ioBuf, 0, read)
                            deflater.setInput(ioBuf, 0, read)
                            while (!deflater.needsInput()) {
                                val count = deflater.deflate(deflateBuf)
                                if (count > 0) emitCompressed(deflateBuf, count)
                            }
                        }
                    }
                    deflater.finish()
                    while (!deflater.finished()) {
                        val count = deflater.deflate(deflateBuf)
                        if (count > 0) {
                            emitCompressed(deflateBuf, count)
                        } else if (deflater.needsInput()) {
                            break
                        }
                    }
                } finally {
                    deflater.end()
                    fileOut?.close()
                }

                val digest = sha256.digest()
                val lfhOffset = writeLocalHeader(
                    nameBytes = nameBytes,
                    method = 8,
                    crc32 = crc.value,
                    compressedSize = compressedSize,
                    uncompressedSize = uncompressedSize,
                    localExtra = ByteArray(0),
                )

                val inMemory = memOut
                if (inMemory != null) {
                    inMemory.writeTo(out)
                } else {
                    FileInputStream(scratchFile).buffered(IO_BUFFER_SIZE).use { scratchIn ->
                        while (true) {
                            val read = scratchIn.read(ioBuf)
                            if (read <= 0) break
                            out.write(ioBuf, 0, read)
                        }
                    }
                    scratchFile.delete()
                }

                centralRecords.add(
                    WrittenCentralRecord(
                        nameBytes = nameBytes,
                        method = 8,
                        crc32 = crc.value,
                        compressedSize = compressedSize,
                        uncompressedSize = uncompressedSize,
                        localHeaderOffset = lfhOffset,
                    )
                )
                recordDigest(entry.name, digest)
            }

            val total = entries.size
            entries.forEachIndexed { index, entry ->
                when (entry) {
                    is ApkEntrySource.Memory -> {
                        writeMemoryEntry(
                            name = entry.name,
                            bytes = entry.bytes,
                            stored = entry.stored,
                            alignment = entry.alignment,
                            includeInManifest = true,
                        )
                    }
                    is ApkEntrySource.FromZip -> {
                        val zip = requireNotNull(entry.zipFile ?: sourceZip) {
                            "sourceZip required for FromZip entry '${entry.name}'"
                        }
                        if (entry.stored) {
                            streamStoredZipEntry(zip, entry)
                        } else {
                            streamDeflatedZipEntry(zip, entry)
                        }
                    }
                }
                if (onProgress != null && (index == total - 1 || index % 25 == 0)) {
                    onProgress(index + 1, total)
                }
            }

            // Write v1 JAR signature entries: MANIFEST.MF, CERT.SF, CERT.RSA
            val manifestBytes = manifestSb.toString().toByteArray(StandardCharsets.UTF_8)
            sha256.reset()
            val manifestDigestB64 = encodeBase64(sha256.digest(manifestBytes))
            val sfHeader = "Signature-Version: 1.0\r\n" +
                "Created-By: XR Patcher Signer 1.0\r\n" +
                "SHA-256-Digest-Manifest: $manifestDigestB64\r\n" +
                "X-Android-APK-Signed: 2\r\n\r\n"
            val sfBytes = (sfHeader + sfSections.toString()).toByteArray(StandardCharsets.UTF_8)
            val pkcs7Der = buildPkcs7SignedData(sfBytes, identity)

            writeMemoryEntry("META-INF/MANIFEST.MF", manifestBytes, stored = false, alignment = 4, includeInManifest = false)
            writeMemoryEntry("META-INF/CERT.SF", sfBytes, stored = false, alignment = 4, includeInManifest = false)
            writeMemoryEntry("META-INF/CERT.RSA", pkcs7Der, stored = false, alignment = 4, includeInManifest = false)

            // Write Central Directory
            val cdStartOffset = out.bytesWritten
            for (rec in centralRecords) {
                val cdh = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(CENTRAL_DIR_HEADER_SIG)
                    putShort(20.toShort())
                    putShort(20.toShort())
                    putShort(0x0800.toShort())
                    putShort(rec.method.toShort())
                    putShort(DOS_TIME.toShort())
                    putShort(DOS_DATE.toShort())
                    putInt(rec.crc32.toInt())
                    putInt(rec.compressedSize.toInt())
                    putInt(rec.uncompressedSize.toInt())
                    putShort(rec.nameBytes.size.toShort())
                    putShort(0.toShort())
                    putShort(0.toShort())
                    putShort(0.toShort())
                    putShort(0.toShort())
                    putInt(0)
                    putInt(rec.localHeaderOffset.toInt())
                }.array()
                out.write(cdh)
                out.write(rec.nameBytes)
            }
            val cdSize = out.bytesWritten - cdStartOffset

            // Write 22-byte End of Central Directory (EOCD)
            val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(EOCD_SIGNATURE)
                putShort(0.toShort())
                putShort(0.toShort())
                putShort(centralRecords.size.toShort())
                putShort(centralRecords.size.toShort())
                putInt(cdSize.toInt())
                putInt(cdStartOffset.toInt())
                putShort(0.toShort())
            }.array()
            out.write(eocd)
            out.flush()
        }
    }

    private fun deflateRaw(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(maxOf(64, input.size / 2))
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) {
                    out.write(buf, 0, count)
                } else if (deflater.needsInput()) {
                    break
                }
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun applyApkSignatureSchemeV2(
        unsignedV2Zip: File,
        outputApk: File,
        identity: SigningIdentity,
    ) {
        RandomAccessFile(unsignedV2Zip, "r").use { file ->
            val fileLen = file.length()
            val eocdOffset = findEocdOffset(file)
                ?: error("Could not locate ZIP End of Central Directory")
            file.seek(eocdOffset + 16)
            val originalCdOffset = readUInt32Le(file)
            val cdSize = eocdOffset - originalCdOffset
            val eocdSize = (fileLen - eocdOffset).toInt()
            val eocdBytes = ByteArray(eocdSize)
            file.seek(eocdOffset)
            file.readFully(eocdBytes)

            val chunkDigests = mutableListOf<ByteArray>()
            hashFileSectionChunks(file, 0L, originalCdOffset, chunkDigests)
            hashFileSectionChunks(file, originalCdOffset, cdSize, chunkDigests)
            hashMemoryChunks(eocdBytes, chunkDigests)

            val topMd = MessageDigest.getInstance("SHA-256")
            topMd.update(0x5a.toByte())
            topMd.update(int32Le(chunkDigests.size))
            for (d in chunkDigests) topMd.update(d)
            val apkContentDigest = topMd.digest()

            val digestEntry = ByteArrayOutputStream().apply {
                write(int32Le(SIG_ALGO_RSA_PKCS1_V1_5_SHA256))
                write(lengthPrefixed32(apkContentDigest))
            }.toByteArray()

            val signedData = ByteArrayOutputStream().apply {
                write(lengthPrefixed32(lengthPrefixed32(digestEntry)))
                write(lengthPrefixed32(lengthPrefixed32(identity.certDer)))
                write(int32Le(0))
            }.toByteArray()

            val sig = Signature.getInstance("SHA256withRSA")
            sig.initSign(identity.privateKey)
            sig.update(signedData)
            val signatureBytes = sig.sign()

            val signatureEntry = ByteArrayOutputStream().apply {
                write(int32Le(SIG_ALGO_RSA_PKCS1_V1_5_SHA256))
                write(lengthPrefixed32(signatureBytes))
            }.toByteArray()

            val signerBlock = ByteArrayOutputStream().apply {
                write(lengthPrefixed32(signedData))
                write(lengthPrefixed32(lengthPrefixed32(signatureEntry)))
                write(lengthPrefixed32(identity.publicKey.encoded))
            }.toByteArray()

            val v2Value = lengthPrefixed32(lengthPrefixed32(signerBlock))
            val pairLen = 4L + v2Value.size.toLong()
            val sizeOfBlock = 8L + pairLen + 8L + 16L

            val signingBlock = ByteArrayOutputStream().apply {
                write(int64Le(sizeOfBlock))
                write(int64Le(pairLen))
                write(int32Le(APK_SIG_BLOCK_V2_ID))
                write(v2Value)
                write(int64Le(sizeOfBlock))
                write(APK_SIG_BLOCK_MAGIC)
            }.toByteArray()

            val patchedEocd = eocdBytes.copyOf()
            val newCdOffset = originalCdOffset + signingBlock.size
            val cdOffsetBytes = int32Le(newCdOffset.toInt())
            System.arraycopy(cdOffsetBytes, 0, patchedEocd, 16, 4)

            outputApk.outputStream().buffered(IO_BUFFER_SIZE).use { out ->
                copyFileRange(file, 0L, originalCdOffset, out)
                out.write(signingBlock)
                copyFileRange(file, originalCdOffset, cdSize, out)
                out.write(patchedEocd)
            }
        }
    }

    private fun hashFileSectionChunks(
        file: RandomAccessFile,
        startOffset: Long,
        length: Long,
        outDigests: MutableList<ByteArray>,
    ) {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var remaining = length
        var pos = startOffset
        file.seek(pos)
        while (remaining > 0) {
            val chunkLen = minOf(remaining, CHUNK_SIZE.toLong()).toInt()
            md.reset()
            md.update(0xa5.toByte())
            md.update(int32Le(chunkLen))
            var chunkRemaining = chunkLen
            while (chunkRemaining > 0) {
                val read = file.read(buffer, 0, minOf(buffer.size, chunkRemaining))
                if (read <= 0) error("Unexpected EOF while hashing APK section")
                md.update(buffer, 0, read)
                chunkRemaining -= read
            }
            outDigests.add(md.digest())
            pos += chunkLen
            remaining -= chunkLen
        }
    }

    private fun hashMemoryChunks(data: ByteArray, outDigests: MutableList<ByteArray>) {
        val md = MessageDigest.getInstance("SHA-256")
        var offset = 0
        while (offset < data.size) {
            val chunkLen = minOf(data.size - offset, CHUNK_SIZE)
            md.reset()
            md.update(0xa5.toByte())
            md.update(int32Le(chunkLen))
            md.update(data, offset, chunkLen)
            outDigests.add(md.digest())
            offset += chunkLen
        }
    }

    private fun copyFileRange(
        file: RandomAccessFile,
        startOffset: Long,
        length: Long,
        out: OutputStream,
    ) {
        file.seek(startOffset)
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var remaining = length
        while (remaining > 0) {
            val read = file.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun findEocdOffset(file: RandomAccessFile): Long? {
        val fileLen = file.length()
        if (fileLen < 22) return null
        val maxSearch = minOf(fileLen, 65535L + 22L).toInt()
        val tail = ByteArray(maxSearch)
        val start = fileLen - maxSearch
        file.seek(start)
        file.readFully(tail)
        for (i in maxSearch - 22 downTo 0) {
            val sig = (tail[i].toInt() and 0xFF) or
                ((tail[i + 1].toInt() and 0xFF) shl 8) or
                ((tail[i + 2].toInt() and 0xFF) shl 16) or
                ((tail[i + 3].toInt() and 0xFF) shl 24)
            if (sig == EOCD_SIGNATURE) {
                val commentLen = (tail[i + 20].toInt() and 0xFF) or
                    ((tail[i + 21].toInt() and 0xFF) shl 8)
                if (i + 22 + commentLen == maxSearch) {
                    return start + i
                }
            }
        }
        return null
    }

    private fun readUInt32Le(file: RandomAccessFile): Long {
        val b = ByteArray(4)
        file.readFully(b)
        return (b[0].toLong() and 0xFF) or
            ((b[1].toLong() and 0xFF) shl 8) or
            ((b[2].toLong() and 0xFF) shl 16) or
            ((b[3].toLong() and 0xFF) shl 24)
    }

    private fun int32Le(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun int64Le(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()

    private fun lengthPrefixed32(data: ByteArray): ByteArray {
        val out = ByteArray(4 + data.size)
        System.arraycopy(int32Le(data.size), 0, out, 0, 4)
        System.arraycopy(data, 0, out, 4, data.size)
        return out
    }

    private fun computeSha256Fingerprint(certDer: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certDer)
        return digest.joinToString(":") { "%02X".format(it) }
    }

    // ---- Pure-Kotlin ASN.1 DER X.509 v3 Certificate & PKCS#7 SignedData builders ----

    private val OID_SHA256_WITH_RSA = intArrayOf(1, 2, 840, 113549, 1, 1, 11)
    private val OID_RSA_ENCRYPTION = intArrayOf(1, 2, 840, 113549, 1, 1, 1)
    private val OID_SHA256 = intArrayOf(2, 16, 840, 1, 101, 3, 4, 2, 1)
    private val OID_PKCS7_DATA = intArrayOf(1, 2, 840, 113549, 1, 7, 1)
    private val OID_PKCS7_SIGNED_DATA = intArrayOf(1, 2, 840, 113549, 1, 7, 2)
    private val OID_CN = intArrayOf(2, 5, 4, 3)
    private val OID_O = intArrayOf(2, 5, 4, 10)
    private val OID_C = intArrayOf(2, 5, 4, 6)

    private fun buildSelfSignedX509Cert(keyPair: KeyPair): ByteArray {
        val serial = BigInteger(63, SecureRandom()).abs().max(BigInteger.ONE)
        val sha256RsaAlgId = derSeq(derOid(OID_SHA256_WITH_RSA), derNull())
        val name = buildX500Name()
        val validity = derSeq(
            derUtcTime("250101000000Z"),
            derUtcTime("491231235959Z"),
        )
        val tbsCert = derSeq(
            derContextExplicit(0, derInteger(BigInteger.valueOf(2))),
            derInteger(serial),
            sha256RsaAlgId,
            name,
            validity,
            name,
            keyPair.public.encoded,
        )

        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(keyPair.private)
        sig.update(tbsCert)
        val signatureBytes = sig.sign()

        return derSeq(
            tbsCert,
            sha256RsaAlgId,
            derBitString(signatureBytes),
        )
    }

    private fun buildPkcs7SignedData(contentToSign: ByteArray, identity: SigningIdentity): ByteArray {
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(identity.certDer)) as X509Certificate

        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(identity.privateKey)
        sig.update(contentToSign)
        val signatureBytes = sig.sign()

        val sha256AlgId = derSeq(derOid(OID_SHA256), derNull())
        val rsaAlgId = derSeq(derOid(OID_RSA_ENCRYPTION), derNull())
        val issuerAndSerial = derSeq(
            cert.issuerX500Principal.encoded,
            derInteger(cert.serialNumber),
        )
        val signerInfo = derSeq(
            derInteger(BigInteger.ONE),
            issuerAndSerial,
            sha256AlgId,
            rsaAlgId,
            derOctetString(signatureBytes),
        )
        val signedData = derSeq(
            derInteger(BigInteger.ONE),
            derSet(sha256AlgId),
            derSeq(derOid(OID_PKCS7_DATA)),
            derContextImplicitConstructed(0, identity.certDer),
            derSet(signerInfo),
        )
        return derSeq(
            derOid(OID_PKCS7_SIGNED_DATA),
            derContextExplicit(0, signedData),
        )
    }

    private fun buildX500Name(): ByteArray {
        val cn = derSet(derSeq(derOid(OID_CN), derUtf8String("XR Patcher Local Signer")))
        val org = derSet(derSeq(derOid(OID_O), derUtf8String("XR Patcher")))
        val country = derSet(derSeq(derOid(OID_C), derPrintableString("US")))
        return derSeq(country, org, cn)
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            len < 65536 -> {
                out.write(0x82)
                out.write(len shr 8)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write(len shr 16)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return derTag(0x30, out.toByteArray())
    }

    private fun derSet(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return derTag(0x31, out.toByteArray())
    }

    private fun derContextExplicit(tagNum: Int, content: ByteArray): ByteArray =
        derTag(0xA0 or tagNum, content)

    private fun derContextImplicitConstructed(tagNum: Int, content: ByteArray): ByteArray =
        derTag(0xA0 or tagNum, content)

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

    private fun derBitString(bytes: ByteArray): ByteArray {
        val out = ByteArray(bytes.size + 1)
        out[0] = 0
        System.arraycopy(bytes, 0, out, 1, bytes.size)
        return derTag(0x03, out)
    }

    private fun derOctetString(bytes: ByteArray): ByteArray = derTag(0x04, bytes)

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derUtf8String(value: String): ByteArray =
        derTag(0x0C, value.toByteArray(StandardCharsets.UTF_8))

    private fun derPrintableString(value: String): ByteArray =
        derTag(0x13, value.toByteArray(StandardCharsets.US_ASCII))

    private fun derUtcTime(value: String): ByteArray =
        derTag(0x17, value.toByteArray(StandardCharsets.US_ASCII))

    private fun derOid(oid: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(oid[0] * 40 + oid[1])
        for (i in 2 until oid.size) {
            var v = oid[i]
            val stack = IntArray(6)
            var idx = 0
            stack[idx++] = v and 0x7F
            v = v ushr 7
            while (v > 0) {
                stack[idx++] = (v and 0x7F) or 0x80
                v = v ushr 7
            }
            for (j in idx - 1 downTo 0) {
                out.write(stack[j])
            }
        }
        return derTag(0x06, out.toByteArray())
    }

    private fun encodeBase64(input: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i++].toInt() and 0xFF
            val hasB1 = i < input.size
            val b1 = if (hasB1) input[i++].toInt() and 0xFF else 0
            val hasB2 = i < input.size
            val b2 = if (hasB2) input[i++].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(alphabet[(triple ushr 18) and 0x3F])
            sb.append(alphabet[(triple ushr 12) and 0x3F])
            sb.append(if (hasB1) alphabet[(triple ushr 6) and 0x3F] else '=')
            sb.append(if (hasB2) alphabet[triple and 0x3F] else '=')
        }
        return sb.toString()
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }
}
