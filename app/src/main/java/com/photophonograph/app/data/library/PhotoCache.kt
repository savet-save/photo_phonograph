package com.photophonograph.app.data.library

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class PhotoCache(private val root: File) {
    data class Cleanup(val freedBytes: Long, val remainingBytes: Long)

    private val lock = Any()
    private val inUse = mutableSetOf<File>()
    private val shared = File(root, "shared")
    private val systemCaptures = File(root, "system-captures")

    fun workspace(prefix: String): File = synchronized(lock) {
        Files.createTempDirectory(root.toPath(), prefix).toFile().also { inUse += it }
    }

    fun captureFile(): File = synchronized(lock) {
        File.createTempFile("capture-", ".jpg", root).also { inUse += it }
    }

    fun systemCaptureFile(): File = synchronized(lock) {
        systemCaptures.mkdirs()
        File.createTempFile("capture-", ".jpg", systemCaptures).also { inUse += it }
    }

    fun restoreSystemCapture(name: String): File? = synchronized(lock) {
        if (!name.matches(Regex("capture-[0-9]+\\.jpg"))) return@synchronized null
        File(systemCaptures, name).also { inUse += it }
    }

    fun shareWorkspace(): File = synchronized(lock) {
        shared.mkdirs()
        val oldest = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        shared.listFiles().orEmpty().filter { it !in inUse && it.lastModified() < oldest }.forEach(::remove)
        Files.createTempDirectory(shared.toPath(), "photo-").toFile().also { inUse += it }
    }

    fun release(file: File) {
        synchronized(lock) { inUse -= file }
    }

    fun discard(file: File) {
        try {
            remove(file)
        } finally {
            release(file)
        }
    }

    suspend fun clearableBytes(): Long = withContext(Dispatchers.IO) {
        synchronized(lock) { clearableFiles().sumOf(::sizeOf) }
    }

    suspend fun clear(): Cleanup = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val files = clearableFiles()
            val before = files.sumOf(::sizeOf)
            files.forEach(::remove)
            val after = files.sumOf(::sizeOf)
            Cleanup((before - after).coerceAtLeast(0), after)
        }
    }

    private fun clearableFiles(): List<File> = root.listFiles().orEmpty().flatMap { file ->
        if ((file == shared || file == systemCaptures) && !Files.isSymbolicLink(file.toPath())) {
            file.listFiles().orEmpty().asList()
        } else {
            listOf(file)
        }
    }.filterNot(inUse::contains)

    private fun sizeOf(file: File): Long {
        if (Files.isSymbolicLink(file.toPath())) return 0
        return if (file.isDirectory) file.listFiles().orEmpty().sumOf(::sizeOf) else file.length()
    }

    private fun remove(file: File) {
        if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory) file.listFiles()?.forEach(::remove)
        file.delete()
    }
}
