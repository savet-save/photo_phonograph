package com.photophonograph.app.data.library

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimespec
import android.util.Log
import android.util.LruCache
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.photophonograph.app.PhotoProcessingWorker
import com.photophonograph.app.R
import com.photophonograph.app.audio.Audio
import com.photophonograph.app.data.photo.PhotoContainer
import com.photophonograph.app.data.photo.PhotoFormat
import com.photophonograph.app.data.photo.PhotoVideo
import com.photophonograph.app.utils.ResourceIOException
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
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

    sealed interface ViewingImport {
        data class Saved(val photo: LibraryPhoto) : ViewingImport
        data class NeedsStaticCopy(val pending: PhotoStore.Import.NeedsStaticCopy) : ViewingImport
    }

    private data class AttachmentVersion(
        val uri: Uri, val device: Long, val inode: Long, val size: Long,
        val modifiedAt: StructTimespec, val changedAt: StructTimespec,
    )

    internal class AudioSnapshot(val file: File, private val workspace: File, private val cache: PhotoCache) : Closeable {
        override fun close() { cache.discard(workspace) }
    }

    private val store = PhotoStore(context)
    private val root = File(context.filesDir, "library")
    private val onboarding = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val videoExportLock = Mutex()
    private val attachmentFingerprints = LruCache<AttachmentVersion, String>(32)
    val photos = dao.observePhotos()

    fun import(uri: Uri, workspace: File, filename: String? = null, requireContainer: Boolean = false) =
        store.import(uri, workspace, filename, requireContainer)

    suspend fun importForViewing(
        uri: Uri, workspace: File, capturedAt: Long?, requireContainer: Boolean,
    ): ViewingImport = withContext(Dispatchers.IO) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            return@withContext saveViewingImport(import(uri, workspace, requireContainer = requireContainer), capturedAt)
        }

        val source = context.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: throw ResourceIOException(R.string.read_selected_file_failed)
        val (result, unchangedVersion) = source.use {
            val version = attachmentVersion(uri, source, requireStart = true)
            val saved = version?.let(attachmentFingerprints::get)?.let { dao.findByImageFingerprint(it) }
            if (saved != null && version == attachmentVersion(uri, source)) {
                return@withContext ViewingImport.Saved(saved)
            }
            source.createInputStream().use { input ->
                val imported = store.import(uri, workspace, input, requireContainer = requireContainer)
                imported to version?.takeIf { it == attachmentVersion(uri, source) }
            }
        }
        val saved = saveViewingImport(result, capturedAt)
        if (unchangedVersion != null && saved is ViewingImport.Saved) {
            saved.photo.imageFingerprint?.let { attachmentFingerprints.put(unchangedVersion, it) }
        }
        saved
    }

    private suspend fun saveViewingImport(result: PhotoStore.Import, capturedAt: Long?): ViewingImport = when (result) {
        is PhotoStore.Import.Ready -> {
            val draft = result.draft
            ViewingImport.Saved(add(
                draft.copy(photoTakenAt = draft.photoTakenAt ?: capturedAt),
                reuseExistingImage = draft.recordings.isNotEmpty(),
            ))
        }
        is PhotoStore.Import.NeedsStaticCopy -> ViewingImport.NeedsStaticCopy(result)
    }

    private fun attachmentVersion(uri: Uri, source: AssetFileDescriptor, requireStart: Boolean = false): AttachmentVersion? {
        if (source.startOffset != 0L) return null
        val descriptor = source.fileDescriptor
        val stat = try {
            if (requireStart && Os.lseek(descriptor, 0L, OsConstants.SEEK_CUR) != 0L) return null
            Os.fstat(descriptor)
        } catch (_: ErrnoException) {
            return null
        }
        // Keep stream-backed and coarse-timestamp sources on the full import path.
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink <= 0L || stat.st_ctim.tv_nsec == 0L) return null
        val declaredLength = source.declaredLength
        if (declaredLength != AssetFileDescriptor.UNKNOWN_LENGTH && declaredLength != stat.st_size) return null
        return AttachmentVersion(uri, stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtim, stat.st_ctim)
    }

    suspend fun prepareNearbyShare(id: String, workspace: File): File {
        val (photo, output) = prepareExport(id, workspace, allowStatic = true)
        val filename = if (photo.hasAudio) photo.exportName(context) else photo.name
        return withContext(Dispatchers.IO) {
            val safeName = filename.substringAfterLast('/').substringAfterLast('\\')
                .filterNot(Char::isISOControl).take(80)
                .takeUnless { it.isBlank() || it in setOf(".", "..", output.name) }
                ?: "photo.${photo.format.extension}"
            Files.move(output.toPath(), File(workspace, safeName).toPath()).toFile()
        }
    }
    fun staticCopy(pending: PhotoStore.Import.NeedsStaticCopy) = store.staticCopy(pending)

    suspend fun installOnboardingPhoto() {
        onDisk {
            if (onboarding.getBoolean("guide_added", false)) return@onDisk null
            val photo = dao.find(OnboardingPhoto.ID) ?: createOnboardingPhoto()
            markOnboardingAdded()
            photo
        }?.let(::enqueue)
    }

    private suspend fun createOnboardingPhoto(): LibraryPhoto {
        val id = OnboardingPhoto.ID
        val directory = directory(id)
        check(directory.isDirectory || directory.mkdirs())
        fun installAsset(asset: String, name: String): File {
            val file = File(directory, name)
            if (!file.isFile) context.assets.open(asset).use { copyDurably(it, file) }
            return file
        }

        val image = installAsset(OnboardingPhoto.IMAGE_ASSET, "original.png")
        val tracks = OnboardingPhoto.captions(context).mapIndexed { index, caption ->
            val number = index + 1
            val trackId = "$id-$number"
            val audio = installAsset(OnboardingPhoto.audioAsset(number), audioName(trackId))
            AudioTrack(trackId, number, Audio.durationMs(audio), recordedAt = null,
                status = TranscriptStatus.EDITED, caption = caption, draftAudioName = audio.name)
        }
        val now = System.currentTimeMillis()
        val photo = LibraryPhoto(
            id = id, name = context.getString(R.string.onboarding_filename), format = PhotoFormat.PNG, imageName = image.name,
            createdAt = now, updatedAt = now, storedTracks = tracks, pendingWork = newId(),
        )
        dao.insert(photo)
        return photo
    }

    private fun markOnboardingAdded() {
        if (!onboarding.edit().putBoolean("guide_added", true).commit()) {
            throw ResourceIOException(R.string.save_onboarding_state_failed)
        }
    }

    suspend fun add(draft: PhotoDraft, reuseExistingImage: Boolean = false): LibraryPhoto {
        val fingerprint = if (reuseExistingImage) withContext(Dispatchers.IO) {
            PhotoContainer.imageFingerprint(draft.image)
        } else null
        val (photo, added) = onDisk {
            val existing = fingerprint?.let { findMatchingImage(it, draft.format) }
            if (existing != null) existing to false else insertDraft(draft, fingerprint) to true
        }
        if (added) enqueue(photo)
        return photo
    }

    private suspend fun findMatchingImage(fingerprint: String, format: PhotoFormat): LibraryPhoto? {
        dao.findByImageFingerprint(fingerprint)?.let { return it }

        val indexed = mutableListOf<LibraryPhoto>()
        var match: LibraryPhoto? = null
        for (photo in dao.withoutImageFingerprint(format)) {
            val existingFingerprint = try {
                PhotoContainer.imageFingerprint(image(photo))
            } catch (error: IOException) {
                Log.w("PhotoPhonograph", "Unable to index photo ${photo.id}", error)
                continue
            }
            val updated = photo.copy(imageFingerprint = existingFingerprint)
            indexed += updated
            if (existingFingerprint == fingerprint) {
                match = updated
                break
            }
        }
        if (indexed.isNotEmpty()) dao.update(indexed)
        return match
    }

    private suspend fun insertDraft(draft: PhotoDraft, fingerprint: String?): LibraryPhoto {
        val id = newId()
        val tracks = draft.recordings.map { it.track.copy(draftAudioName = audioName(it.track.id)) }
        val now = System.currentTimeMillis()
        val entry = LibraryPhoto(
            id = id, name = draft.name, format = draft.format, imageName = "original." + draft.format.extension,
            createdAt = now, updatedAt = now, storedTracks = tracks,
            pendingWork = if (tracks.isNotEmpty()) newId() else null, warning = draft.warning,
            photoTakenAt = draft.photoTakenAt, imageFingerprint = fingerprint,
        )
        val directory = directory(id)
        check(directory.mkdirs())
        try {
            copyDurably(draft.image, File(directory, entry.imageName))
            draft.recordings.forEach { (track, audio) -> copyDurably(audio, File(directory, audioName(track.id))) }
            dao.insert(entry)
        } catch (error: IOException) {
            directory.deleteRecursively()
            throw error
        }
        return entry
    }

    suspend fun saveRecording(
        id: String, audio: File, durationMs: Long, recordedAt: Long, overwriteId: String? = null,
    ): LibraryPhoto = onDisk {
        val old = find(id)
        val tracks = old.tracks
        val replaced = overwriteId?.let { old.findTrack(it) }
        val number = replaced?.number ?: tracks.nextTrackNumber() ?: throw ResourceIOException(R.string.max_tracks_saved)
        val audioId = newId()
        val name = audioName(audioId)
        val saved = File(directory(id), name)
        copyDurably(audio, saved)
        val caption = replaced?.caption ?: old.standaloneCaption.takeIf { tracks.isEmpty() } ?: PhotoCaption()
        val track = AudioTrack(audioId, number, durationMs, recordedAt, caption = caption.copy(text = ""),
            draftAudioName = name)
        val entry = old.withTracks((tracks.filterNot { it.number == number } + track).sortedBy { it.number }).copy(
            pendingWork = newId(), warning = null, updatedAt = System.currentTimeMillis(),
        )
        dao.update(entry)
        replaced?.draftAudioName?.let { File(directory(id), it).delete() }
        entry
    }.also(::enqueue)

    suspend fun editTranscript(id: String, trackId: String?, text: String?, title: String) {
        updateCaptions(id, setOf(trackId), markEdited = true) { _, caption ->
            caption.copy(text = text ?: caption.text, title = title)
        }
    }

    // A null key identifies the standalone caption. A null value removes only the subtitle.
    suspend fun saveCaptionEdits(id: String, changes: Map<String?, CaptionBounds?>) {
        updateCaptions(id, changes.keys, markEdited = changes.containsValue(null)) { trackId, caption ->
            val bounds = changes.getValue(trackId)
            if (bounds == null) PhotoCaption(title = caption.title) else caption.copy(bounds = bounds)
        }
    }

    private suspend fun updateCaptions(
        id: String, trackIds: Set<String?>, markEdited: Boolean,
        update: (String?, PhotoCaption) -> PhotoCaption,
    ) {
        onDisk {
            val old = find(id)
            val now = if (markEdited) System.currentTimeMillis() else old.updatedAt
            val entry = if (!old.hasAudio && trackIds == setOf(null)) {
                val caption = update(null, old.standaloneCaption)
                if (caption == old.standaloneCaption) return@onDisk null
                old.copy(storedCaption = caption, updatedAt = now)
            } else {
                val tracks = old.tracks
                if (!tracks.map { it.id }.containsAll(trackIds)) throw ResourceIOException(R.string.recording_updated_retry)
                val edited = tracks.map { track ->
                    if (track.id !in trackIds) return@map track
                    val caption = update(track.id, track.caption)
                    val status = if (caption.text != track.caption.text) TranscriptStatus.EDITED else track.status
                    track.copy(caption = caption, status = status)
                }
                if (edited == tracks) return@onDisk null
                old.withTracks(edited).copy(pendingWork = newId(), updatedAt = now)
            }
            dao.update(entry)
            entry
        }?.let(::enqueue)
    }

    suspend fun retryTranscription(id: String, trackId: String) {
        onDisk {
            val old = find(id)
            val track = old.findTrack(trackId)
            val entry = old.replaceTrack(track.copy(status = TranscriptStatus.PENDING)).copy(pendingWork = newId())
            dao.update(entry)
            entry
        }.let(::enqueue)
    }

    suspend fun deleteRecording(id: String, trackId: String): Int {
        val (entry, number, previousWork) = onDisk {
            val old = find(id)
            val removed = old.findTrack(trackId)
            val tracks = old.tracks.filterNot { it.id == trackId }
            val entry = old.withTracks(tracks).copy(
                pendingWork = newId(), warning = old.warning.takeIf { tracks.isNotEmpty() },
                updatedAt = System.currentTimeMillis(),
            )
            dao.update(entry)
            removed.draftAudioName?.let { File(directory(id), it).delete() }
            Triple(entry, removed.number, old.pendingWork)
        }
        enqueue(entry)
        if (previousWork != null) {
            try {
                WorkManager.getInstance(context).cancelUniqueWork(workName(id, previousWork))
            } catch (error: IllegalStateException) {
                Log.w("PhotoPhonograph", "Unable to cancel superseded photo processing", error)
            }
        }
        return number
    }

    suspend fun delete(id: String) = delete(setOf(id))

    suspend fun delete(ids: Set<String>) {
        onDisk {
            if (OnboardingPhoto.ID in ids && !onboarding.getBoolean("guide_added", false)) markOnboardingAdded()
            dao.deletePhotos(ids)
            // Startup reconciliation retries cleanup of orphaned directories.
            ids.forEach { directory(it).deleteRecursively() }
        }
    }

    suspend fun details(id: String): Details = onDisk {
        val photo = find(id)
        val file = image(photo)
        if (!file.isFile) throw ResourceIOException(R.string.read_photo_details_failed)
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
                snapshotAudio(entry, entry.findTrack(audioId)).also { snapshot = it }
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { snapshot?.close() }
            throw error
        }
    }

    suspend fun pendingPhoto(id: String, work: String): LibraryPhoto? = withContext(Dispatchers.IO) {
        dao.find(id)?.takeIf { it.pendingWork == work }
    }

    suspend fun saveTranscription(id: String, work: String, trackId: String, result: String?) {
        onDisk {
            val current = dao.find(id) ?: return@onDisk
            if (current.pendingWork != work) return@onDisk
            val track = current.tracks.firstOrNull { it.id == trackId && it.status == TranscriptStatus.PENDING }
                ?: return@onDisk
            dao.update(current.replaceTrack(track.copy(
                caption = track.caption.copy(text = result ?: track.caption.text),
                status = if (result == null) TranscriptStatus.FAILED else TranscriptStatus.RECOGNIZED,
            )))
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
                dao.update(old.withTracks(old.tracks.map { it.copy(draftAudioName = null) })
                    .copy(imageName = name, pendingWork = null))
                image(old).delete()
                old.tracks.mapNotNull(AudioTrack::draftAudioName).forEach { File(directory(id), it).delete() }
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
                if (gallery) store.saveToGallery(file, photo.format, photo.exportName(context))
                else store.copyToUri(file, checkNotNull(uri))
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { cache.discard(temp) }
        }
    }

    suspend fun exportVideo(id: String, trackId: String, uri: Uri) = writeVideo(id, trackId) { _, output ->
        store.copyToUri(output, uri)
    }

    private suspend fun <T> writeVideo(id: String, trackId: String, save: (LibraryPhoto, File) -> T): T = withContext(Dispatchers.IO) {
        videoExportLock.withLock {
            val temp = cache.workspace("export-")
            try {
                val (photo, bitmap, recording) = onDisk {
                    val photo = find(id)
                    val track = photo.findTrack(trackId)
                    val audio = copyAudio(photo, track, temp)
                    Triple(photo, store.decode(image(photo), PhotoVideo.MAX_SIDE), TrackRecording(track, audio))
                }
                try {
                    val output = File(temp, "output.mp4")
                    PhotoVideo.write(bitmap, recording, output)
                    save(photo, output)
                } finally {
                    bitmap.recycle()
                }
            } finally {
                cache.discard(temp)
            }
        }
    }

    suspend fun share(id: String, phonographFile: Boolean = false): Pair<File, String> = prepareShare { directory ->
        val (photo, file) = prepareExport(id, directory)
        val extension = if (phonographFile) "pph" else photo.format.extension
        val mime = if (phonographFile) PhotoContainer.DOCUMENT_MIME else photo.format.mime
        nameShareFile(file, directory, photo, extension) to mime
    }

    suspend fun shareVideo(id: String, trackId: String): Pair<File, String> = prepareShare { directory ->
        writeVideo(id, trackId) { photo, file ->
            nameShareFile(file, directory, photo, "mp4") to "video/mp4"
        }
    }

    private suspend fun prepareShare(prepare: suspend (File) -> Pair<File, String>) = withContext(Dispatchers.IO) {
        val directory = cache.shareWorkspace()
        try {
            prepare(directory).also { cache.release(directory) }
        } catch (error: Exception) {
            cache.discard(directory)
            throw error
        }
    }

    private fun nameShareFile(source: File, directory: File, photo: LibraryPhoto, extension: String): File {
        val filename = photo.exportName(context, extension).substringAfterLast('/').substringAfterLast('\\')
            .filterNot(Char::isISOControl)
        return Files.move(source.toPath(), File(directory, filename).toPath()).toFile()
    }

    suspend fun reconcile() {
        onDisk {
            val entries = dao.list()
            val byId = entries.associateBy { it.id }
            root.listFiles()?.forEach { directory ->
                val photo = byId[directory.name]
                if (photo == null) directory.deleteRecursively()
                else {
                    val kept = photo.tracks.mapNotNull(AudioTrack::draftAudioName).toSet() + photo.imageName
                    directory.listFiles()?.filterNot { it.name in kept }?.forEach { it.delete() }
                }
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
                .enqueueUniqueWork(workName(photo.id, work), ExistingWorkPolicy.KEEP, request)
        } catch (error: IllegalStateException) {
            // The pending token stays in Room so the next startup can enqueue it again.
            Log.w("PhotoPhonograph", "Unable to schedule saved photo processing", error)
        }
    }

    private suspend fun prepareExport(
        id: String,
        workspace: File,
        allowStatic: Boolean = false,
    ): Pair<LibraryPhoto, File> {
        val output = File(workspace, "output")
        val (entry, snapshot) = onDisk {
            val photo = find(id)
            if (!allowStatic && !photo.hasAudio) throw ResourceIOException(R.string.record_before_export)
            if (photo.pendingWork == null) {
                image(photo).copyTo(output)
                photo to null
            } else {
                photo to parts(photo, workspace)
            }
        }
        withContext(Dispatchers.IO) {
            if (snapshot != null) snapshot.stage(output)
            else if (entry.hasAudio) PhotoContainer.verify(output)
        }
        return entry to output
    }

    private inner class PhotoParts(val photo: LibraryPhoto, val original: File, val recordings: List<TrackRecording>) {
        fun stage(output: File) {
            if (recordings.isEmpty()) original.copyTo(output)
            else store.stage(original, recordings, output, photo.photoTakenAt)
        }
    }

    private fun parts(photo: LibraryPhoto, workspace: File): PhotoParts {
        val source = image(photo)
        val opened = PhotoContainer.open(source, workspace)
        val original = if (opened.image == source) source.copyTo(File(workspace, "original")) else opened.image
        val recordings = photo.tracks.map { track ->
            val audio = track.draftAudioName?.let { name ->
                File(directory(photo.id), name).copyTo(File(workspace, name))
            } ?: opened.payload?.audio?.get(track.number) ?: throw ResourceIOException(R.string.cannot_read_recording)
            TrackRecording(track, audio)
        }
        return PhotoParts(photo, original, recordings)
    }

    private fun snapshotAudio(photo: LibraryPhoto, track: AudioTrack): AudioSnapshot {
        val workspace = cache.workspace("playback-")
        try {
            return AudioSnapshot(copyAudio(photo, track, workspace), workspace, cache)
        } catch (error: Exception) {
            cache.discard(workspace)
            throw error
        }
    }

    private fun copyAudio(photo: LibraryPhoto, track: AudioTrack, workspace: File): File =
        track.draftAudioName?.let { name ->
            File(directory(photo.id), name).copyTo(File(workspace, "recording.m4a"))
        } ?: PhotoContainer.extractAudio(image(photo), workspace, track.number)

    private suspend fun find(id: String) = dao.find(id) ?: throw ResourceIOException(R.string.photo_removed)
    private fun LibraryPhoto.findTrack(id: String) = tracks.firstOrNull { it.id == id }
        ?: throw ResourceIOException(R.string.recording_updated_retry)
    private fun LibraryPhoto.replaceTrack(track: AudioTrack) = withTracks(tracks.map {
        if (it.id == track.id) track else it
    })
    private fun directory(id: String) = File(root, id)
    private fun image(photo: LibraryPhoto) = File(directory(photo.id), photo.imageName)
    private fun audioName(id: String) = "audio-$id.m4a"
    private fun workName(id: String, work: String) = "photo-$id-$work"
    private fun newId() = UUID.randomUUID().toString()

    // Publish new file names before switching the Room pointer. Old files remain usable until the update succeeds.
    private fun copyDurably(source: File, destination: File) =
        source.inputStream().use { copyDurably(it, destination) }

    private fun copyDurably(source: InputStream, destination: File) {
        val writing = File.createTempFile(".writing-", null, destination.parentFile)
        try {
            writing.outputStream().buffered().use { source.copyTo(it) }
            RandomAccessFile(writing, "rw").use { it.fd.sync() }
            Files.move(writing.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            writing.delete()
        }
    }

    private suspend fun <T> onDisk(action: suspend () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { action() } }
}
