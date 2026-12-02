package com.photophonograph.app.data.photo

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException

internal object StaticPhoto {
    /** Checks for formats with content beyond the first image, such as Motion Photo and MPF JPEG. */
    fun isStatic(file: File, format: PhotoFormat): Boolean {
        try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                return when (format) {
                    PhotoFormat.JPEG -> scanJpeg(input)
                    PhotoFormat.PNG -> scanPng(input)
                }
            }
        } catch (exception: EOFException) {
            throw IOException("照片文件不完整", exception)
        }
    }

    private fun scanJpeg(input: DataInputStream): Boolean {
        check(input.readUnsignedShort() == 0xffd8)
        var scanning = false
        while (true) {
            if (input.readUnsignedByte() != 0xff) {
                if (scanning) continue
                throw IOException("JPG 标记无效")
            }
            var marker: Int
            do marker = input.readUnsignedByte() while (marker == 0xff)
            when {
                marker == 0xd9 -> return input.read() == -1
                marker == 1 -> continue
                scanning && (marker == 0 || marker in 0xd0..0xd7) -> continue
                marker == 0 || marker == 0xd8 || marker in 0xd0..0xd7 -> throw IOException("JPG 标记无效")
                else -> {
                    val length = input.readUnsignedShort()
                    if (length < 2) throw IOException("JPG 标记长度无效")
                    input.skipFully((length - 2).toLong())
                    scanning = marker == 0xda || (scanning && marker == 0xdc)
                }
            }
        }
    }

    private fun scanPng(input: DataInputStream): Boolean {
        input.readLong() // PNG signature already checked.
        while (true) {
            val length = input.readInt()
            if (length < 0) throw IOException("PNG 数据块长度无效")
            when (input.readInt()) {
                0x6163544c -> return false // acTL
                0x49454e44 -> {
                    if (length != 0) throw IOException("PNG 结束标记无效")
                    input.readInt() // CRC
                    return input.read() == -1
                }
                else -> input.skipFully(length.toLong() + 4) // Chunk data and CRC.
            }
        }
    }

    private fun DataInputStream.skipFully(length: Long) {
        var remaining = length
        while (remaining > 0) {
            val skipped = skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                readUnsignedByte()
                remaining--
            }
        }
    }
}
