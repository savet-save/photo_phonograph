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
import com.photophonograph.app.audio.Audio
import com.photophonograph.app.audio.DEFAULT_SEEK_SPEED
import com.photophonograph.app.audio.MicrophoneRecording
import com.photophonograph.app.data.library.CaptionBounds
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.OnboardingPhoto
import com.photophonograph.app.data.library.PhotoStore
import com.photophonograph.app.data.photo.PhotoContainer
import java.io.File
import java.io.IOException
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

internal enum class AlbumSort(val label: String, val comparator: Comparator<LibraryPhoto>) {
    NEWEST("最近添加", compareByDescending<LibraryPhoto> { it.createdAt }.thenBy { it.id }),
    OLDEST("最早添加", compareBy<LibraryPhoto> { it.createdAt }.thenBy { it.id }),
    MODIFIED("最近修改", compareByDescending<LibraryPhoto> { it.updatedAt }
        .thenByDescending { it.createdAt }.thenBy { it.id }),
}

internal data class CaptionVisibility(val photos: Boolean, val onboarding: Boolean) {
    fun forPhoto(photoId: String?) = if (photoId == OnboardingPhoto.ID) onboarding else photos
}

internal class EditorViewModel(application: Application) : AndroidViewModel(application) {
    data class RecordingState(val photoId: String, val since: Long? = null)
    data class ImportState(val loading: Boolean = false, val staticCopyName: String? = null)

    sealed interface Event {
        data class OpenPhotos(val ids: List<String>) : Event
        data class Message(val text: String) : Event
        data class Share(val file: File, val mime: String) : Event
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
    private val recording = MutableStateFlow<RecordingState?>(null)
    private val captions = MutableStateFlow(CaptionVisibility(
        photos = preferences.getBoolean("captions_visible", false),
        onboarding = preferences.getBoolean("onboarding_captions_visible", true),
    ))
    private var recorder: ActiveRecording? = null
    private var staticCopyDecision: CompletableDeferred<Boolean>? = null

    private val albumPreferences = app.getSharedPreferences("album", 0)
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

    fun open(uri: Uri, captured: File? = null, capturedAt: Long? = null) =
        importPhotos(listOf(uri), captured, capturedAt)

    fun openSelected(uris: List<Uri>) = importPhotos(uris.distinct())

    private fun importPhotos(uris: List<Uri>, captured: File? = null, capturedAt: Long? = null) {
        if (uris.isEmpty() || importing.value.loading || importing.value.staticCopyName != null) {
            captured?.let(app.cache::discard)
            return
        }
        importing.value = ImportState(loading = true)
        viewModelScope.launch {
            val imported = mutableListOf<String>()
            var firstWarning: String? = null
            var failed = 0
            try {
                for (uri in uris) {
                    try {
                        val photo = importPhoto(uri, capturedAt) ?: continue
                        if (imported.isEmpty()) firstWarning = photo.warning
                        imported += photo.id
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        failed++
                        if (uris.size == 1) report("无法打开照片", error)
                        else Log.w("PhotoPhonograph", "Unable to import selected photo", error)
                    }
                }
            } finally {
                if (captured != null) withContext(NonCancellable + Dispatchers.IO) { app.cache.discard(captured) }
                importing.value = ImportState()
            }
            if (imported.isNotEmpty()) eventChannel.trySend(Event.OpenPhotos(imported))
            if (uris.size > 1 && failed > 0) message("有 " + failed + " 张照片无法导入")
            else firstWarning?.let(::message)
        }
    }

    fun resolveStaticCopy(convert: Boolean) {
        staticCopyDecision?.complete(convert)
    }

    private suspend fun importPhoto(uri: Uri, capturedAt: Long?): LibraryPhoto? {
        val workspace = app.cache.workspace("import-")
        try {
            val draft = when (val result = withContext(Dispatchers.IO) { library.import(uri, workspace) }) {
                is PhotoStore.Import.Ready -> result.draft
                is PhotoStore.Import.NeedsStaticCopy -> {
                    val decision = CompletableDeferred<Boolean>()
                    staticCopyDecision = decision
                    importing.value = ImportState(staticCopyName = result.name)
                    val convert = try {
                        decision.await()
                    } finally {
                        staticCopyDecision = null
                        importing.value = ImportState(loading = true)
                    }
                    if (!convert) return null
                    withContext(Dispatchers.IO) { library.staticCopy(result) }
                }
            }
            return library.add(draft.copy(photoTakenAt = draft.photoTakenAt ?: capturedAt))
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
            report("无法开始录音", error)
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
                        if (audio.length() > PhotoContainer.MAX_AUDIO) throw IOException("录音超过容量上限")
                        value
                    } catch (error: Exception) {
                        throw IOException("未保存这次录音，请录制一段更长的音频后重试", stopped.exceptionOrNull() ?: error)
                    }
                }
                library.saveRecording(active.id, audio, duration, active.recordedAt, active.overwriteId)
                message("录音已保存")
            } catch (error: Exception) {
                report("无法保存录音", error)
            } finally {
                withContext(Dispatchers.IO) { app.cache.discard(active.workspace) }
                recording.value = null
            }
        }
    }

    fun editTranscript(id: String, trackId: String?, text: String?, title: String) = action("无法保存字幕") {
        library.editTranscript(id, trackId, text, title)
    }

    fun saveCaptionBounds(id: String, trackId: String?, bounds: CaptionBounds) = action("无法保存字幕位置") {
        library.saveCaptionBounds(id, trackId, bounds)
    }

    fun retryTranscription(id: String, trackId: String) = action("无法重新转写") {
        library.retryTranscription(id, trackId)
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
                report("无法移除照片", error)
            } finally {
                done(success)
            }
        }
    }

    fun export(id: String, uri: Uri? = null, gallery: Boolean = false) = action("无法导出照片") {
        try {
            library.export(id, uri, gallery)
            message(if (gallery) "已保存到系统图库" else "已保存留声照片")
        } catch (error: Exception) {
            if (uri != null) withContext(NonCancellable + Dispatchers.IO) {
                runCatching { DocumentsContract.deleteDocument(app.contentResolver, uri) }
            }
            throw error
        }
    }

    fun share(id: String) = action("无法生成分享文件") {
        val (file, mime) = library.share(id)
        eventChannel.send(Event.Share(file, mime))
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
        val detail = (error as? IOException)?.message?.takeIf { text -> text.any { it in '一'..'龥' } }
        message(detail ?: label)
    }

    override fun onCleared() {
        stopRecording()
    }
}
