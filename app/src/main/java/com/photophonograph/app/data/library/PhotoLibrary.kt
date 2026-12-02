package com.photophonograph.app.data.library

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.photophonograph.app.PhotoProcessingWorker
import com.photophonograph.app.data.photo.PhotoContainer
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class PhotoLibrary(private val context: Context, private val dao: LibraryDao, private val cache: PhotoCache) {
    data class Details(val photo: LibraryPhoto, val fileBytes: Long, val photoTakenAt: Long?)

    internal class AudioSnapshot(val file: File, private val workspace: File, private val cache: PhotoCache) : Closeable {
        override fun close() { cache.discard(workspace) }
    }

    private val store = PhotoStore(context)
    private val root = File(context.filesDir, "library")
    private val lock = Mutex()
    val photos = dao.observePhotos()

    fun import(uri: Uri, workspace: File) = store.import(uri, workspace)
    fun staticCopy(pending: PhotoStore.Import.NeedsStaticCopy) = store.staticCopy(pending)

    suspend fun add(draft: PhotoDraft): LibraryPhoto = onDisk {
        val id = newId()
        val audioId = draft.audio?.let { newId() }
        val now = System.currentTimeMillis()
        val entry = LibraryPhoto(
            id = id, name = draft.name, format = draft.format, imageName = "original." + draft.format.extension,
            createdAt = now, updatedAt = now, audioId = audioId,
            draftAudioName = audioId?.let { "audio-" + it + ".m4a" },
            durationMs = draft.durationMs, transcript = draft.transcript, transcriptStatus = draft.transcriptStatus,
            pendingWork = audioId?.let { newId() }, warning = draft.warning,
            photoTakenAt = draft.photoTakenAt, recordedAt = draft.recordedAt,
        )
        val directory = directory(id)
        check(directory.mkdirs())
        try {
            copyDurably(draft.image, File(directory, entry.imageName))
            draft.audio?.let { copyDurably(it, File(directory, checkNotNull(entry.draftAudioName))) }
            dao.insert(entry)
        } catch (error: IOException) {
            directory.deleteRecursively()
            throw error
        }
        entry
    }.also(::enqueue)

    suspend fun saveRecording(id: String, audio: File, durationMs: Long, recordedAt: Long): LibraryPhoto = onDisk {
        val old = find(id)
        val audioId = newId()
        val name = "audio-" + audioId + ".m4a"
        val saved = File(directory(id), name)
        copyDurably(audio, saved)
        val entry = old.copy(
            audioId = audioId, draftAudioName = name, durationMs = durationMs,
            transcript = "", transcriptStatus = TranscriptStatus.PENDING, pendingWork = newId(),
            warning = null, updatedAt = System.currentTimeMillis(), recordedAt = recordedAt,
        )
        dao.update(entry)
        old.draftAudioName?.let { File(directory(id), it).delete() }
        entry
    }.also(::enqueue)

    suspend fun editTranscript(id: String, text: String) {
        onDisk {
            val old = find(id)
            val entry = old.copy(
                transcript = text, transcriptStatus = TranscriptStatus.EDITED,
                pendingWork = if (old.hasAudio) newId() else null,
                updatedAt = System.currentTimeMillis(),
            )
            dao.update(entry)
            entry
        }.let(::enqueue)
    }

    suspend fun retryTranscription(id: String) {
        onDisk {
            val old = find(id)
            check(old.hasAudio)
            val entry = old.copy(transcriptStatus = TranscriptStatus.PENDING, pendingWork = newId())
            dao.update(entry)
            entry
        }.let(::enqueue)
    }

    suspend fun delete(id: String) {
        onDisk {
            dao.delete(id)
            directory(id).deleteRecursively()
        }
    }

    suspend fun details(id: String): Details = onDisk {
        val photo = find(id)
        val file = image(photo)
        if (!file.isFile) throw IOException("无法读取照片详情")
        Details(photo, file.length(), photo.photoTakenAt ?: store.photoTakenAt(file))
    }

    suspend fun preview(id: String, maxSide: Int): Bitmap = withContext(Dispatchers.IO) {
        val first = find(id)
        try {
            store.decode(image(first), maxSide)
        } catch (error: IOException) {
            val current = find(id)
            if (current.imageName == first.imageName) throw error
            store.decode(image(current), maxSide)
        }
    }

    suspend fun openAudio(id: String, audioId: String): AudioSnapshot {
        var snapshot: AudioSnapshot? = null
        try {
            return onDisk {
                val entry = find(id)
                if (entry.audioId != audioId) throw IOException("录音已更新，请重新播放")
                snapshotAudio(entry).also { snapshot = it }
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { snapshot?.close() }
            throw error
        }
    }

    suspend fun pendingPhoto(id: String, work: String): LibraryPhoto? = withContext(Dispatchers.IO) {
        dao.find(id)?.takeIf { it.pendingWork == work }
    }

    suspend fun saveTranscription(id: String, work: String, result: String?) {
        onDisk {
            val current = dao.find(id) ?: return@onDisk
            if (current.pendingWork != work || current.transcriptStatus != TranscriptStatus.PENDING) return@onDisk
            dao.update(current.copy(
                transcript = result ?: current.transcript,
                transcriptStatus = if (result == null) TranscriptStatus.FAILED else TranscriptStatus.RECOGNIZED,
            ))
        }
    }

    suspend fun archive(id: String, work: String) {
        val temp = cache.workspace("archive-")
        try {
            val output = File(temp, "output")
            val snapshot = onDisk {
                val photo = dao.find(id)?.takeIf { it.pendingWork == work } ?: return@onDisk null
                parts(photo, temp)
            } ?: return
            withContext(Dispatchers.IO) { snapshot.stage(output) }
            onDisk {
                val old = dao.find(id)?.takeIf { it.pendingWork == work } ?: return@onDisk
                val name = "saved-" + work + "." + old.format.extension
                val saved = File(directory(id), name)
                copyDurably(output, saved)
                dao.update(old.copy(imageName = name, draftAudioName = null, pendingWork = null))
                image(old).delete()
                old.draftAudioName?.let { File(directory(id), it).delete() }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { cache.discard(temp) }
        }
    }

    suspend fun export(id: String, uri: Uri?, gallery: Boolean) {
        val temp = cache.workspace("export-")
        try {
            val (photo, file) = prepareExport(id, temp)
            withContext(Dispatchers.IO) {
                if (gallery) store.saveToGallery(file, photo.format, photo.exportName())
                else store.copyToUri(file, checkNotNull(uri))
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { cache.discard(temp) }
        }
    }

    suspend fun share(id: String): Pair<File, String> {
        var workspace: File? = null
        try {
            val directory = withContext(Dispatchers.IO) { cache.shareWorkspace().also { workspace = it } }
            val (photo, file) = prepareExport(id, directory)
            val named = File(directory, photo.exportName())
            withContext(Dispatchers.IO) { Files.move(file.toPath(), named.toPath()) }
            cache.release(directory)
            return named to photo.format.mime
        } catch (error: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { workspace?.let(cache::discard) }
            throw error
        }
    }

    suspend fun reconcile() {
        onDisk {
            val entries = dao.list()
            val byId = entries.associateBy { it.id }
            root.listFiles()?.forEach { directory ->
                val photo = byId[directory.name]
                if (photo == null) directory.deleteRecursively()
                else directory.listFiles()?.filter { it.name != photo.imageName && it.name != photo.draftAudioName }
                    ?.forEach { it.delete() }
            }
            entries.filter { it.pendingWork != null }
        }.forEach(::enqueue)
    }

    private fun enqueue(photo: LibraryPhoto) {
        val work = photo.pendingWork ?: return
        val request = OneTimeWorkRequestBuilder<PhotoProcessingWorker>()
            .setInputData(workDataOf(PhotoProcessingWorker.PHOTO_ID to photo.id, PhotoProcessingWorker.WORK_ID to work))
            .build()
        try {
            WorkManager.getInstance(context)
                .enqueueUniqueWork("photo-" + photo.id + "-" + work, ExistingWorkPolicy.KEEP, request)
        } catch (error: IllegalStateException) {
            // The pending token stays in Room so the next startup can enqueue it again.
            Log.w("PhotoPhonograph", "Unable to schedule saved photo processing", error)
        }
    }

    private suspend fun prepareExport(id: String, workspace: File): Pair<LibraryPhoto, File> {
        val output = File(workspace, "output")
        val (entry, snapshot) = onDisk {
            val photo = find(id)
            if (!photo.hasAudio) throw IOException("请先录音")
            if (photo.pendingWork == null) {
                image(photo).copyTo(output)
                photo to null
            } else {
                photo to parts(photo, workspace)
            }
        }
        withContext(Dispatchers.IO) {
            if (snapshot != null) snapshot.stage(output)
            else PhotoContainer.verify(output)
        }
        return entry to output
    }

    private inner class PhotoParts(val photo: LibraryPhoto, val original: File, val audio: File) {
        fun stage(output: File) = store.stage(
            original, audio, photo.transcript, photo.transcriptStatus, photo.durationMs, output,
            photo.photoTakenAt, photo.recordedAt,
        )
    }

    private fun parts(photo: LibraryPhoto, workspace: File): PhotoParts {
        val source = image(photo)
        val opened = PhotoContainer.open(source, workspace)
        val original = if (opened.image == source) source.copyTo(File(workspace, "original")) else opened.image
        val audio = photo.draftAudioName?.let { name ->
            File(directory(photo.id), name).copyTo(File(workspace, "recording.m4a"))
        } ?: opened.payload?.audio ?: throw IOException("录音无法读取")
        return PhotoParts(photo, original, audio)
    }

    private fun snapshotAudio(photo: LibraryPhoto): AudioSnapshot {
        val workspace = cache.workspace("playback-")
        try {
            val audio = photo.draftAudioName?.let { name ->
                File(directory(photo.id), name).copyTo(File(workspace, "recording.m4a"))
            } ?: PhotoContainer.open(image(photo), workspace).let { opened ->
                if (opened.image != image(photo)) opened.image.delete()
                opened.payload?.audio
            } ?: throw IOException("录音无法读取")
            return AudioSnapshot(audio, workspace, cache)
        } catch (error: Exception) {
            cache.discard(workspace)
            throw error
        }
    }

    private suspend fun find(id: String) = dao.find(id) ?: throw IOException("照片已移出相册")
    private fun directory(id: String) = File(root, id)
    private fun image(photo: LibraryPhoto) = File(directory(photo.id), photo.imageName)
    private fun newId() = UUID.randomUUID().toString()

    // Publish new file names before switching the Room pointer. Old files remain usable until the update succeeds.
    private fun copyDurably(source: File, destination: File) {
        val writing = File.createTempFile(".writing-", null, destination.parentFile)
        try {
            source.copyTo(writing, overwrite = true)
            RandomAccessFile(writing, "rw").use { it.fd.sync() }
            Files.move(writing.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            writing.delete()
        }
    }

    private suspend fun <T> onDisk(action: suspend () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { action() } }
}
