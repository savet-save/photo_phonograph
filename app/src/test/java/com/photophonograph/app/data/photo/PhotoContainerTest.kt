package com.photophonograph.app.data.photo

import com.photophonograph.app.R
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhotoContainerTest {
    @get:Rule val temp = TemporaryFolder()

    private val original = byteArrayOf(-1, -40, -1, -32, 0, 2, -1, -39)
    private val transcript = """{"text":"你好，照片"}""".toByteArray()
    private val manifest = """{"durationMs":13000,"transcriptStatus":"edited"}""".toByteArray()
    private val unsupportedWarning = R.string.container_version_warning

    @Test
    fun zipDescriptionAndLocatorMatchVersionOneLayout() {
        val (file, audio) = createPhoto()
        val bytes = file.readBytes()
        assertArrayEquals(original, bytes.copyOfRange(0, original.size))
        assertArrayEquals(byteArrayOf(0x50, 0x4b, 3, 4), bytes.copyOfRange(original.size, original.size + 4))

        val locatorStart = bytes.size - 32
        val locator = ByteBuffer.wrap(bytes, locatorStart, 32)
        assertEquals(original.size.toLong(), locator.long)
        assertEquals(15, locator.int)
        assertEquals(1, locator.int)
        val signature = ByteArray(16).also { locator.get(it) }
        assertEquals("PHOTO-PHONOGRAPH", signature.toString(Charsets.US_ASCII))
        assertEquals(0, locator.remaining())

        val descriptionStart = locatorStart - 15
        val description = ByteBuffer.wrap(bytes, descriptionStart, 15)
        val headersAndIds = ByteArray(11).also { description.get(it) }
        assertArrayEquals(byteArrayOf(1, 0, 1, 1, 2, 0, 1, 1, 3, 0, 4), headersAndIds)
        assertEquals(CRC32().apply { update(bytes, original.size, descriptionStart - original.size) }.value.toInt(), description.int)

        PhotoContainer.verify(file)
        val result = PhotoContainer.open(file, temp.newFolder())
        assertArrayEquals(original, result.image.readBytes())
        val payload = checkNotNull(result.payload)
        assertArrayEquals(audio, payload.audio.getValue(1).readBytes())
        assertArrayEquals(transcript, payload.transcript)
        assertArrayEquals(manifest, payload.manifest)
    }

    @Test
    fun unknownFutureVersionKeepsOriginalPhoto() {
        val (file) = createPhoto()
        replaceDescription(file, version = 3) { byteArrayOf(3, 0, -1) }
        assertEquals(unsupportedWarning, assertOriginalOnly(file).warningRes)
    }

    @Test
    fun reorderedFieldsAndUnknownOptionalFieldKeepPayloadReadable() {
        val (file, audio) = createPhoto()
        replaceDescription(file) { description ->
            description.copyOfRange(8, 15) + byteArrayOf(99, 0, 3, 1, 2, 3) +
                description.copyOfRange(4, 8) + description.copyOfRange(0, 4)
        }
        PhotoContainer.verify(file)
        val result = PhotoContainer.open(file, temp.newFolder())
        assertArrayEquals(original, result.image.readBytes())
        assertArrayEquals(audio, checkNotNull(result.payload).audio.getValue(1).readBytes())
        assertNull(result.warningRes)
    }

    @Test
    fun unsupportedEightByteChecksumKeepsOriginalPhoto() {
        val (file) = createPhoto()
        replaceDescription(file) {
            byteArrayOf(1, 0, 1, 1, 2, 0, 1, 127, 3, 0, 8) + ByteArray(8)
        }
        assertEquals(unsupportedWarning, assertOriginalOnly(file).warningRes)
    }

    @Test
    fun truncatedDescriptionKeepsOriginalPhoto() {
        val (file) = createPhoto()
        replaceDescription(file) { it.copyOf(it.size - 1) }
        assertOriginalOnly(file)
    }

    @Test
    fun corruptedZipKeepsOriginalPhoto() {
        val (file) = createPhoto()
        RandomAccessFile(file, "rw").use {
            it.seek(original.size.toLong())
            it.writeByte(0)
        }
        assertOriginalOnly(file)
    }

    @Test
    fun fourTracksRoundTripAndCanBeExtractedIndividually() {
        val photo = temp.newFile("original.jpg").apply { writeBytes(original) }
        val recordings = (1..4).associateWith { number ->
            temp.newFile("recording-$number.m4a").apply { writeBytes(ByteArray(64) { number.toByte() }) }
        }
        val export = temp.newFile("talking.jpg")
        PhotoContainer.write(photo, PhotoContainer.Payload(recordings, transcript, manifest), export)
        PhotoContainer.verify(export)

        val result = PhotoContainer.open(export, temp.newFolder())
        assertArrayEquals(original, result.image.readBytes())
        val opened = checkNotNull(result.payload)
        assertEquals(recordings.keys, opened.audio.keys)
        for ((number, recording) in recordings) {
            assertArrayEquals(recording.readBytes(), opened.audio.getValue(number).readBytes())
        }
        val workspace = temp.newFolder()
        assertArrayEquals(recordings.getValue(3).readBytes(), PhotoContainer.extractAudio(export, workspace, 3).readBytes())
        assertEquals(listOf("audio-3.m4a"), workspace.list()?.toList())
    }

    private fun assertOriginalOnly(file: File): PhotoContainer.Opened {
        val result = PhotoContainer.open(file, temp.newFolder())
        assertArrayEquals(original, result.image.readBytes())
        assertNull(result.payload)
        assertNotNull(result.warningRes)
        return result
    }

    private fun replaceDescription(file: File, version: Int = 1, transform: (ByteArray) -> ByteArray) {
        val bytes = file.readBytes()
        val locatorStart = bytes.size - 32
        val locator = ByteBuffer.wrap(bytes.copyOfRange(locatorStart, bytes.size))
        val descriptionStart = locatorStart - locator.getInt(8)
        val description = transform(bytes.copyOfRange(descriptionStart, locatorStart))
        locator.putInt(8, description.size)
        locator.putInt(12, version)
        file.outputStream().use {
            it.write(bytes, 0, descriptionStart)
            it.write(description)
            it.write(locator.array())
        }
    }

    private fun createPhoto(): Pair<File, ByteArray> {
        val photo = temp.newFile("original.jpg").apply { writeBytes(original) }
        val audio = ByteArray(256 * 1024).also { java.util.Random(42).nextBytes(it) }
        val audioFile = temp.newFile("audio.m4a").apply { writeBytes(audio) }
        val export = temp.newFile("talking.jpg")
        PhotoContainer.write(photo, PhotoContainer.Payload(mapOf(1 to audioFile), transcript, manifest), export)
        return export to audio
    }
}
