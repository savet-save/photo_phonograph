package com.photophonograph.app.ui.nearby

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhotoWireTest {
    @get:Rule val temp = TemporaryFolder()

    private val photo = ByteArray(70_003) { it.toByte() }

    @Test
    fun sequentialPhotosPreserveBytesAndBoundaries() {
        val frame = encodePhoto()
        val received = temp.newFile()
        DataInputStream(ByteArrayInputStream(frame + frame)).use { input ->
            assertEquals(photo.size.toLong(), PhotoWire.receive(input, received, 2L * photo.size))
            assertArrayEquals(photo, received.readBytes())
            assertEquals(photo.size.toLong(), PhotoWire.receive(input, received, photo.size.toLong()))
            assertArrayEquals(photo, received.readBytes())
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun rejectsFrameLargerThanAdvertisedBeforeWriting() {
        val received = temp.newFile()
        DataInputStream(ByteArrayInputStream(encodePhoto())).use { input ->
            assertThrows(IllegalArgumentException::class.java) {
                PhotoWire.receive(input, received, photo.size.toLong() - 1)
            }
        }
        assertEquals(0L, received.length())
    }

    @Test
    fun rejectsCorruptedOrTruncatedFrames() {
        val frame = encodePhoto()
        val received = temp.newFile()
        val corrupted = frame.copyOf().apply { this[8] = 42 }
        DataInputStream(ByteArrayInputStream(corrupted)).use { input ->
            assertThrows(IllegalArgumentException::class.java) {
                PhotoWire.receive(input, received, MAX_PHOTO_BYTES)
            }
        }
        DataInputStream(ByteArrayInputStream(frame.copyOf(frame.size - 1))).use { input ->
            assertThrows(EOFException::class.java) {
                PhotoWire.receive(input, received, MAX_PHOTO_BYTES)
            }
        }
    }

    private fun encodePhoto(): ByteArray {
        val file = temp.newFile().apply { writeBytes(photo) }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { PhotoWire.send(file, it) }
        return bytes.toByteArray()
    }
}
