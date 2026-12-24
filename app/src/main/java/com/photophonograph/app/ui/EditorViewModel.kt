package com.photophonograph.app.ui

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.audio.Audio
import com.photophonograph.app.audio.DEFAULT_SEEK_SPEED
import com.photophonograph.app.audio.MicrophoneRecording
import com.photophonograph.app.data.library.CaptionBounds
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.OnboardingPhoto
import com.photophonograph.app.data.library.PhotoLibrary
import com.photophonograph.app.data.photo.PhotoContainer
import com.photophonograph.app.utils.ResourceIOException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class AlbumSort(@param:androidx.annotation.StringRes val label: Int, val comparator: Comparator<LibraryPhoto>) {
    NEWEST(R.string.sort_newest, compareByDescending<LibraryPhoto> { it.createdAt }.thenBy { it.id }),
    OLDEST(R.string.sort_oldest, compareBy<LibraryPhoto> { it.createdAt }.thenBy { it.id }),
    MODIFIED(R.string.sort_modified, compareByDescending<LibraryPhoto> { it.updatedAt }
        .thenByDescending { it.createdAt }.thenBy { it.id }),
}

internal data class CaptionVisibility(val photos: Boolean, val onboarding: Boolean) {
    fun forPhoto(photoId: String?) = if (photoId == OnboardingPhoto.ID) onboarding else photos
}

internal enum class CameraMode(@param:androidx.annotation.StringRes val label: Int) {
    IN_APP(R.string.camera_mode_in_app),
    SYSTEM(R.string.camera_mode_system),
}

internal class EditorViewModel(application: Application) : AndroidViewModel(application) {
    data class RecordingState(val photoId: String, val since: Long? = null)
    data class ImportState(val loading: Boolean = false, val staticCopyName: String? = null)

    sealed interface Event {
        data class OpenPhotos(val ids: List<String>) : Event
        data class Message(val text: String) : Event
        data class Share(val file: File, val mime: String, val toWeChat: Boolean) : Event
    }

    private data class ActiveRecording(
        val id: String, val overwriteId: String?, val workspace: File,
        val recording: MicrophoneRecording, val recordedAt: Long,
    )

    private val app = application as PhotoApp
    val library = app.library
    private val preferences = app.getSharedPreferences("viewer", 0)
    private val eventChannel = Channel<Event>(Channel.BUFFERED)
    private val importing = MutableStateFlow(ImportState())
    private val exportingVideos = MutableStateFlow(0)
    private val recording = MutableStateFlow<RecordingState?>(null)
    private val captions = MutableStateFlow(CaptionVisibility(
        photos = preferences.getBoolean("captions_visible", false),
        onboarding = preferences.getBoolean("onboarding_captions_visible", true),
    ))
    private var recorder: ActiveRecording? = null
    private var staticCopyDecision: CompletableDeferred<Boolean>? = null

    private val albumPreferences = app.getSharedPreferences("album", 0)
    var cameraMode: CameraMode
        get() = CameraMode.entries.find { it.name == albumPreferences.getString("camera_mode", null) }
            ?: CameraMode.IN_APP
        set(mode) { albumPreferences.edit { putString("camera_mode", mode.name) } }

    private val _albumSort = MutableStateFlow(
        AlbumSort.entries.find { it.name == albumPreferences.getString("sort", null) } ?: AlbumSort.NEWEST,
    )
    val albumSort = _albumSort.asStateFlow()
    val photos = combine(library.photos, albumSort) { photos, sort ->
        photos.sortedWith(sort.comparator)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun setAlbumSort(sort: AlbumSort) {
        albumPreferences.edit { putString("sort", sort.name) }
        _albumSort.value = sort
    }
    val importState = importing.asStateFlow()
    val videoExports = exportingVideos.asStateFlow()
    val recordingState = recording.asStateFlow()
    val captionVisibility = captions.asStateFlow()
    val events = eventChannel.receiveAsFlow()
    var seekSpeed: Float
        get() = preferences.getFloat("seek_speed", DEFAULT_SEEK_SPEED)
        set(speed) { preferences.edit { putFloat("seek_speed", speed) } }

    fun toggleCaptions(photoId: String) {
        val current = captions.value
        val visible = !current.forPhoto(photoId)
        if (photoId == OnboardingPhoto.ID) {
            preferences.edit { putBoolean("onboarding_captions_visible", visible) }
            captions.value = current.copy(onboarding = visible)
        } else {
            preferences.edit { putBoolean("captions_visible", visible) }
            captions.value = current.copy(photos = visible)
        }
    }

    fun hiddenCaptionNumbers(photoId: String): Set<Int> =
        preferences.getStringSet(captionSelectionKey(photoId), null)
            ?.mapNotNull(String::toIntOrNull)?.toSet().orEmpty()

    fun saveCaptionSelection(photoId: String, hidden: Set<Int>) {
        val key = captionSelectionKey(photoId)
        preferences.edit {
            if (hidden.isEmpty()) remove(key)
            else putStringSet(key, hidden.mapTo(mutableSetOf(), Int::toString))
        }
    }

    private fun captionSelectionKey(photoId: String) = "hidden_caption_numbers_$photoId"

    fun open(uri: Uri, captured: File? = null, capturedAt: Long? = null, requireContainer: Boolean = false) =
        importPhotos(listOf(uri), captured, capturedAt, requireContainer)

    fun openSelected(uris: List<Uri>) = importPhotos(uris.distinct())

    private fun importPhotos(
        uris: List<Uri>, captured: File? = null, capturedAt: Long? = null, requireContainer: Boolean = false,
    ) {
        if (uris.isEmpty() || importing.value.loading || importing.value.staticCopyName != null) {
            captured?.let(app.cache::discard)
            return
        }
        importing.value = ImportState(loading = true)
        viewModelScope.launch {
            val imported = linkedSetOf<String>()
            var firstWarning: String? = null
            var failed = 0
            try {
                for (uri in uris) {
                    try {
                        val photo = importPhoto(uri, capturedAt, requireContainer) ?: continue
                        if (imported.isEmpty()) firstWarning = photo.warning
                        imported += photo.id
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        failed++
                        if (uris.size == 1) report(app.getString(R.string.open_photo_failed), error)
                        else Log.w("PhotoPhonograph", "Unable to import selected photo", error)
                    }
                }
            } finally {
                if (captured != null) withContext(NonCancellable + Dispatchers.IO) { app.cache.discard(captured) }
                importing.value = ImportState()
            }
            if (imported.isNotEmpty()) eventChannel.trySend(Event.OpenPhotos(imported.toList()))
            if (uris.size > 1 && failed > 0) message(app.getString(R.string.import_failed_count, failed))
            else firstWarning?.let(::message)
        }
    }

    fun resolveStaticCopy(convert: Boolean) {
        staticCopyDecision?.complete(convert)
    }

    private suspend fun importPhoto(uri: Uri, capturedAt: Long?, requireContainer: Boolean): LibraryPhoto? {
        val workspace = app.cache.workspace("import-")
        try {
            return when (val result = library.importForViewing(uri, workspace, capturedAt, requireContainer)) {
                is PhotoLibrary.ViewingImport.Saved -> result.photo
                is PhotoLibrary.ViewingImport.NeedsStaticCopy -> {
                    val decision = CompletableDeferred<Boolean>()
                    staticCopyDecision = decision
                    importing.value = ImportState(staticCopyName = result.pending.name)
                    val convert = try {
                        decision.await()
                    } finally {
                        staticCopyDecision = null
                        importing.value = ImportState(loading = true)
                    }
                    if (!convert) return null
                    val draft = withContext(Dispatchers.IO) { library.staticCopy(result.pending) }
                    library.add(draft.copy(photoTakenAt = draft.photoTakenAt ?: capturedAt))
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { app.cache.discard(workspace) }
        }
    }

    fun startRecording(id: String, overwriteId: String?) {
        if (recording.value != null) return
        var workspace: File? = null
        try {
            val directory = app.cache.workspace("recording-")
            workspace = directory
            val recordedAt = System.currentTimeMillis()
            val active = MicrophoneRecording.start(app, File(directory, "recording.m4a"))
            recorder = ActiveRecording(id, overwriteId, directory, active, recordedAt)
            active.onLimit = { if (recorder?.recording === active) stopRecording() }
            active.onError = { if (recorder?.recording === active) stopRecording() }
            recording.value = RecordingState(id, SystemClock.elapsedRealtime())
        } catch (error: Exception) {
            workspace?.let(app.cache::discard)
            report(app.getString(R.string.start_recording_failed), error)
        }
    }

    fun stopRecording() {
        val active = recorder ?: return
        recorder = null
        recording.value = RecordingState(active.id)
        app.scope.launch {
            try {
                val audio = active.recording.file
                val duration = withContext(Dispatchers.IO) {
                    val stopped = runCatching { active.recording.finish() }
                    try {
                        val value = Audio.durationMs(audio)
                        if (audio.length() > PhotoContainer.MAX_AUDIO) throw ResourceIOException(R.string.recording_size_limit)
                        value
                    } catch (error: Exception) {
                        throw ResourceIOException(R.string.record_again_longer, stopped.exceptionOrNull() ?: error)
                    }
                }
                library.saveRecording(active.id, audio, duration, active.recordedAt, active.overwriteId)
                message(app.getString(R.string.recording_saved))
            } catch (error: Exception) {
                report(app.getString(R.string.save_recording_failed), error)
            } finally {
                withContext(Dispatchers.IO) { app.cache.discard(active.workspace) }
                recording.value = null
            }
        }
    }

    fun editTranscript(id: String, trackId: String?, text: String?, title: String) = action(app.getString(R.string.save_captions_failed)) {
        library.editTranscript(id, trackId, text, title)
    }

    fun saveCaptionBounds(id: String, trackId: String?, bounds: CaptionBounds) = action(app.getString(R.string.save_caption_position_failed)) {
        library.saveCaptionBounds(id, trackId, bounds)
    }

    fun retryTranscription(id: String, trackId: String) = action(app.getString(R.string.retry_transcript_failed)) {
        library.retryTranscription(id, trackId)
    }

    fun deleteRecording(id: String, trackId: String) = action(app.getString(R.string.delete_recording_failed)) {
        val number = library.deleteRecording(id, trackId)
        val hidden = hiddenCaptionNumbers(id)
        if (number in hidden) saveCaptionSelection(id, hidden - number)
    }

    fun remove(id: String, done: () -> Unit) = removePhotos(setOf(id)) { success ->
        if (success) done()
    }

    fun removePhotos(ids: Set<String>, done: (Boolean) -> Unit) {
        viewModelScope.launch {
            var success = false
            try {
                library.delete(ids)
                preferences.edit { ids.forEach { remove(captionSelectionKey(it)) } }
                success = true
            } catch (error: Exception) {
                report(app.getString(R.string.remove_photo_failed), error)
            } finally {
                done(success)
            }
        }
    }

    fun export(id: String, uri: Uri? = null, gallery: Boolean = false) =
        saveExport(uri, if (gallery) R.string.saved_to_gallery else R.string.saved_phonograph_photo, R.string.export_photo_failed) {
            library.export(id, uri, gallery)
        }

    fun exportVideo(id: String, trackId: String, uri: Uri) =
        saveExport(uri, R.string.saved_video, R.string.export_video_failed) {
            whileGeneratingVideo { library.exportVideo(id, trackId, uri) }
        }

    private suspend fun <T> whileGeneratingVideo(generate: suspend () -> T): T {
        exportingVideos.value++
        try {
            return generate()
        } finally {
            exportingVideos.value--
        }
    }

    private fun saveExport(uri: Uri?, saved: Int, failed: Int, write: suspend () -> Unit) =
        action(app.getString(failed)) {
            try {
                write()
                message(app.getString(saved))
            } catch (error: Exception) {
                if (uri != null) withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(app.contentResolver, uri) }
                }
                throw error
            }
        }

    fun share(id: String) = share(toWeChat = false) { library.share(id) }

    fun sharePhonographToWeChat(id: String) = share(toWeChat = true) { library.share(id, phonographFile = true) }

    fun shareVideoToWeChat(id: String, trackId: String) = share(toWeChat = true) {
        whileGeneratingVideo { library.shareVideo(id, trackId) }
    }

    private fun share(toWeChat: Boolean, prepare: suspend () -> Pair<File, String>) =
        action(app.getString(R.string.share_file_failed)) {
            val (file, mime) = prepare()
            eventChannel.send(Event.Share(file, mime, toWeChat))
        }

    fun message(text: String) { eventChannel.trySend(Event.Message(text)) }

    private fun action(label: String, task: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                task()
            } catch (error: Exception) {
                report(label, error)
            }
        }
    }

    private fun report(label: String, error: Exception) {
        if (error is CancellationException) throw error
        Log.e("PhotoPhonograph", label, error)
        val detail = (error as? ResourceIOException)?.let { app.getString(it.messageRes) }
        message(detail ?: label)
    }

    override fun onCleared() {
        stopRecording()
    }
}
