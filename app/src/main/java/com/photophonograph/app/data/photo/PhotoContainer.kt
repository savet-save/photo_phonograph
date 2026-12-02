package com.photophonograph.app.data.photo

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal enum class PhotoFormat(val extension: String, val mime: String) {
    JPEG("jpg", "image/jpeg"),
    PNG("png", "image/png");

    companion object {
        private val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

        fun read(file: File): PhotoFormat = file.inputStream().buffered().use { input ->
            val header = ByteArray(pngSignature.size)
            try {
                DataInputStream(input).readFully(header)
            } catch (_: java.io.EOFException) {
                throw IOException("照片文件不完整")
            }
            when {
                header.contentEquals(pngSignature) -> PNG
                header[0].toInt() == -1 && header[1].toInt() == -40 && header[2].toInt() == -1 -> JPEG
                else -> throw IOException("请选择 JPG 或 PNG 照片")
            }
        }
    }
}

internal object PhotoContainer {
    private val containerSignature = "PHOTO-PHONOGRAPH".toByteArray(Charsets.US_ASCII)
    internal const val FORMAT_VERSION = 1
    private const val LOCATOR_SIZE = 32
    private const val MAX_DESCRIPTION_SIZE = 64 * 1024
    private const val TLV_HEADER_SIZE = 3
    private const val ARCHIVE_TYPE = 1
    private const val CHECKSUM_ALGORITHM = 2
    private const val CHECKSUM_VALUE = 3
    private const val ZIP = 1
    private const val CRC_32 = 1
    private const val BUFFER_SIZE = 64 * 1024
    internal const val MAX_AUDIO = 128L * 1024 * 1024
    private const val MAX_TRANSCRIPT = 1024L * 1024
    private const val MAX_MANIFEST = 4096L
    private const val MAX_ZIP = MAX_AUDIO + 2L * 1024 * 1024
    private const val AUDIO = "audio.m4a"
    private const val TRANSCRIPT = "transcript.json"
    private const val MANIFEST = "manifest.json"
    private val entries = setOf(AUDIO, TRANSCRIPT, MANIFEST)

    data class Payload(val audio: File, val transcript: ByteArray, val manifest: ByteArray)
    data class Opened(val image: File, val format: PhotoFormat, val payload: Payload?, val warning: String? = null)
    private data class Locator(
        val imageSize: Long,
        val archiveSize: Long,
        val descriptionSize: Long,
        val version: Int,
    )

    private class ArchiveSink(private val destination: OutputStream) : OutputStream() {
        val checksum = CRC32()
        private var size = 0L

        override fun write(value: Int) {
            if (size >= MAX_ZIP) throw IOException("照片的附加数据过大")
            destination.write(value)
            checksum.update(value)
            size++
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length > MAX_ZIP - size) throw IOException("照片的附加数据过大")
            destination.write(bytes, offset, length)
            checksum.update(bytes, offset, length)
            size += length
        }
        // Closing the ZIP leaves the enclosing file open for the description and locator.
    }

    fun write(image: File, payload: Payload, destination: File) {
        if (payload.audio.length() !in 1..MAX_AUDIO ||
            payload.transcript.size > MAX_TRANSCRIPT || payload.manifest.size > MAX_MANIFEST
        ) throw IOException("录音或字幕超过文件格式的容量上限")

        require(image.canonicalFile != destination.canonicalFile && payload.audio.canonicalFile != destination.canonicalFile)
        DataOutputStream(destination.outputStream().buffered()).use { output ->
            val imageSize = image.inputStream().use { it.copyTo(output, BUFFER_SIZE) }
            val archive = ArchiveSink(output)
            ZipOutputStream(archive).use { zip ->
                zip.putNextEntry(ZipEntry(AUDIO))
                payload.audio.inputStream().use { it.copyTo(zip, BUFFER_SIZE) }
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(TRANSCRIPT))
                zip.write(payload.transcript)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(payload.manifest)
                zip.closeEntry()
            }
            val description = zipDescription(archive.checksum.value.toInt())
            output.write(description)
            output.writeLong(imageSize)
            output.writeInt(description.size)
            output.writeInt(FORMAT_VERSION)
            output.write(containerSignature)
        }
    }

    /** The caller supplies an empty, app-owned working directory. */
    fun open(source: File, directory: File): Opened {
        val format = PhotoFormat.read(source)
        RandomAccessFile(source, "r").use { input ->
            val locator = readLocator(input) ?: return Opened(source, format, null)
            val image = File(directory, "photo.${format.extension}")
            input.seek(0)
            image.outputStream().buffered().use { output -> copyRange(input, output, locator.imageSize) }
            val unsupported = Opened(image, format, null, "当前版本无法读取这张照片的录音和字幕")
            if (locator.version != FORMAT_VERSION) return unsupported

            val audio = File(directory, AUDIO)
            val zip = File(directory, "import.zip")
            try {
                val expectedCrc = readZipChecksum(input, locator) ?: return unsupported
                val checksum = CRC32()
                input.seek(locator.imageSize)
                CheckedOutputStream(zip.outputStream().buffered(), checksum).use { output ->
                    copyRange(input, output, locator.archiveSize)
                }
                if (checksum.value != expectedCrc) throw IOException("ZIP checksum mismatch")

                ZipFile(zip).use { archive ->
                    if (archive.size() != entries.size || archive.entries().toList().map { it.name }.toSet() != entries) {
                        throw IOException("Unexpected ZIP entries")
                    }
                    val recording = archive.entryWithin(AUDIO, MAX_AUDIO)
                    val transcript = archive.entryWithin(TRANSCRIPT, MAX_TRANSCRIPT)
                    val manifest = archive.entryWithin(MANIFEST, MAX_MANIFEST)
                    audio.outputStream().buffered().use { output ->
                        archive.getInputStream(recording).use { inputStream ->
                            copyEntry(inputStream, output, recording)
                        }
                    }
                    return Opened(image, format, Payload(audio, readEntry(archive, transcript), readEntry(archive, manifest)))
                }
            } catch (_: IOException) {
                audio.delete()
                return Opened(image, format, null, "录音或字幕数据已损坏，已打开原图")
            } finally {
                zip.delete()
            }
        }
    }

    fun verify(file: File) {
        RandomAccessFile(file, "r").use { input ->
            val locator = readLocator(input) ?: throw IOException("照片留音定位区缺失")
            if (locator.version != FORMAT_VERSION) throw IOException("照片留音版本无效")
            val expectedCrc = readZipChecksum(input, locator) ?: throw IOException("归档格式或校验算法不受支持")
            input.seek(locator.imageSize)
            val checksum = CRC32()
            val target = object : OutputStream() {
                override fun write(value: Int) = checksum.update(value)
                override fun write(bytes: ByteArray, offset: Int, length: Int) = checksum.update(bytes, offset, length)
            }
            copyRange(input, target, locator.archiveSize)
            if (checksum.value != expectedCrc) throw IOException("保存时录音和字幕校验失败")
        }
    }

    private fun ZipFile.entryWithin(name: String, limit: Long): ZipEntry {
        val entry = getEntry(name) ?: throw IOException("Missing ZIP entry")
        if (entry.isDirectory || entry.size !in 1..limit) throw IOException("Invalid ZIP entry size")
        return entry
    }

    private fun readEntry(zip: ZipFile, entry: ZipEntry): ByteArray {
        val output = java.io.ByteArrayOutputStream(entry.size.toInt())
        zip.getInputStream(entry).use { copyEntry(it, output, entry) }
        return output.toByteArray()
    }

    private fun copyEntry(input: InputStream, output: OutputStream, entry: ZipEntry) {
        val checksum = CRC32()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            total += count
            if (total > entry.size) throw IOException("ZIP entry exceeds its declared size")
            checksum.update(buffer, 0, count)
            output.write(buffer, 0, count)
        }
        if (total != entry.size || checksum.value != entry.crc) throw IOException("Invalid ZIP entry")
    }

    private fun zipDescription(crc: Int): ByteArray =
        ByteBuffer.allocate(3 * TLV_HEADER_SIZE + 2 + Int.SIZE_BYTES).apply {
            put(ARCHIVE_TYPE.toByte())
            putShort(1)
            put(ZIP.toByte())
            put(CHECKSUM_ALGORITHM.toByte())
            putShort(1)
            put(CRC_32.toByte())
            put(CHECKSUM_VALUE.toByte())
            putShort(Int.SIZE_BYTES.toShort())
            putInt(crc)
        }.array()

    private fun readLocator(input: RandomAccessFile): Locator? {
        val locatorStart = input.length() - LOCATOR_SIZE
        if (locatorStart < 0) return null
        input.seek(locatorStart)
        val bytes = ByteBuffer.wrap(ByteArray(LOCATOR_SIZE).also { input.readFully(it) })
        val imageSize = bytes.long
        val descriptionSize = bytes.int.toLong() and 0xffffffffL
        val version = bytes.int
        val signature = ByteArray(containerSignature.size).also { bytes.get(it) }
        if (!signature.contentEquals(containerSignature)) return null
        if (imageSize !in 8..locatorStart || descriptionSize > locatorStart - imageSize) {
            throw IOException("照片留音定位区无效")
        }
        return Locator(imageSize, locatorStart - imageSize - descriptionSize, descriptionSize, version)
    }

    /** Null means the description is well formed, but its archive or checksum ID is unsupported. */
    private fun readZipChecksum(input: RandomAccessFile, locator: Locator): Long? {
        if (locator.descriptionSize !in 1..MAX_DESCRIPTION_SIZE.toLong()) throw IOException("描述区长度无效")
        input.seek(locator.imageSize + locator.archiveSize)
        val description = ByteBuffer.wrap(ByteArray(locator.descriptionSize.toInt()).also { input.readFully(it) })
        var archiveType: Int? = null
        var algorithm: Int? = null
        var checksum: ByteArray? = null
        while (description.hasRemaining()) {
            if (description.remaining() < TLV_HEADER_SIZE) throw IOException("描述字段头不完整")
            val type = description.get().toInt() and 0xff
            val length = description.short.toInt() and 0xffff
            if (length > description.remaining()) throw IOException("描述字段长度超出范围")
            val end = description.position() + length
            when (type) {
                ARCHIVE_TYPE -> {
                    if (archiveType != null || length != 1) throw IOException("归档类型字段无效")
                    archiveType = description.get().toInt() and 0xff
                }
                CHECKSUM_ALGORITHM -> {
                    if (algorithm != null || length != 1) throw IOException("校验算法字段无效")
                    algorithm = description.get().toInt() and 0xff
                }
                CHECKSUM_VALUE -> {
                    if (checksum != null) throw IOException("校验值字段重复")
                    checksum = ByteArray(length).also { description.get(it) }
                }
            }
            description.position(end)
        }
        if (archiveType == null || algorithm == null || checksum == null) throw IOException("缺少必需描述字段")
        if (archiveType != ZIP || algorithm != CRC_32) return null
        if (locator.archiveSize !in 1..MAX_ZIP || checksum.size != Int.SIZE_BYTES) {
            throw IOException("ZIP 长度或校验值长度无效")
        }
        return ByteBuffer.wrap(checksum).int.toLong() and 0xffffffffL
    }

    private fun copyRange(input: RandomAccessFile, output: OutputStream, length: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = length
        while (remaining > 0) {
            val size = minOf(remaining, buffer.size.toLong()).toInt()
            input.readFully(buffer, 0, size)
            output.write(buffer, 0, size)
            remaining -= size
        }
    }
}
