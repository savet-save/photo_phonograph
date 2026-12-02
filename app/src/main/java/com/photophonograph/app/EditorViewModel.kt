package com.photophonograph.app

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class EditorViewModel(app: Application) : AndroidViewModel(app) {
    data class State(
        val draft: PhotoDraft? = null,
        val busy: String? = null,
        val message: String = "",
        val recordingSince: Long? = null,
        val staticCopy: PhotoStore.Import.NeedsStaticCopy? = null,
    ) {
        val idle get() = busy == null && recordingSince == null && staticCopy == null
    }

    sealed interface Event {
        data class Share(val file: File, val mime: String) : Event
    }

    private val context = app
    private val store = PhotoStore(app)
    private val recognizer = MandarinRecognizer(app.assets)
    private val state = MutableStateFlow(State())
    private val event = Channel<Event>(Channel.BUFFERED)
    private val workspace = Files.createTempDirectory(app.cacheDir.toPath(), "phonograph-").toFile()
    private var recorder: MicrophoneRecording? = null
    val ui = state.asStateFlow()
    val events = event.receiveAsFlow()

    fun open(uri: Uri, captured: File? = null) {
        if (!state.value.idle) {
            captured?.delete()
            return
        }
        work("正在打开照片…", "无法打开照片", {
            try {
                store.import(uri, workspace)
            } finally {
                captured?.delete()
            }
        }) { result ->
            when (result) {
                is PhotoStore.Import.Ready -> replaceDraft(result.draft)
                is PhotoStore.Import.NeedsStaticCopy -> state.update { it.copy(staticCopy = result) }
            }
        }
    }

    fun resolveStaticCopy(convert: Boolean) {
        val pending = state.value.staticCopy ?: return
        state.update { it.copy(staticCopy = null) }
        if (!convert) {
            deleteLater(pending.directory)
            return
        }
        work("正在生成静态照片…", "无法生成静态照片", {
            try {
                store.staticCopy(pending)
            } catch (error: Exception) {
                pending.directory.deleteRecursively()
                throw error
            }
        }, onSuccess = ::replaceDraft)
    }

    fun message(text: String) = state.update { it.copy(message = text) }

    fun editTranscript(text: String) {
        if (!state.value.idle) return
        val draft = state.value.draft ?: return
        if (draft.transcript == text) return
        state.update { it.copy(draft = draft.copy(transcript = text, transcriptStatus = TranscriptStatus.EDITED)) }
    }

    fun startRecording() {
        if (!state.value.idle) return
        val draft = state.value.draft ?: return
        var file: File? = null
        try {
            val target = Files.createTempFile(draft.directory.toPath(), "recording-", ".m4a").toFile()
            file = target
            val active = MicrophoneRecording.start(context, target)
            recorder = active
            active.onLimit = { if (recorder === active) stopRecording() }
            active.onError = { if (recorder === active) stopRecording() }
            state.update { it.copy(recordingSince = SystemClock.elapsedRealtime(), message = "") }
        } catch (error: Exception) {
            file?.delete()
            report("无法开始录音", error)
        }
    }

    fun stopRecording() {
        val active = recorder ?: return
        val draft = state.value.draft ?: return
        recorder = null
        state.update { it.copy(recordingSince = null) }
        work("正在保存录音…", "这段录音无法保存", {
            val stopped = runCatching { active.finish() }
            try {
                val duration = Audio.durationMs(active.file)
                if (active.file.length() > PhotoContainer.MAX_AUDIO) throw IOException("录音超过容量上限")
                duration
            } catch (error: Exception) {
                active.file.delete()
                throw IOException("请录制一段更长的音频后重试", stopped.exceptionOrNull() ?: error)
            }
        }) { duration ->
            draft.audio?.delete()
            state.update {
                it.copy(draft = draft.copy(audio = active.file, durationMs = duration, transcript = "",
                    transcriptStatus = TranscriptStatus.PENDING))
            }
            transcribe()
        }
    }

    fun transcribe() {
        val draft = state.value.draft ?: return
        val audio = draft.audio ?: return
        work("正在离线转写…", "转写失败，录音已保留", {
            try {
                recognizer.transcribe(audio) { ensureActive() }
            } catch (error: LinkageError) {
                throw IOException("此设备无法加载语音识别库", error)
            }
        }, onError = {
            state.update { it.copy(draft = draft.copy(transcriptStatus = TranscriptStatus.FAILED)) }
        }) { text ->
            state.update {
                if (text.isBlank()) {
                    it.copy(
                        draft = draft.copy(transcriptStatus = TranscriptStatus.FAILED),
                        message = "没有识别到清晰语音。可以重试或手动填写字幕。",
                    )
                } else {
                    it.copy(draft = draft.copy(transcript = text, transcriptStatus = TranscriptStatus.RECOGNIZED))
                }
            }
        }
    }

    fun export(uri: Uri? = null, gallery: Boolean = false) {
        val draft = state.value.draft
        if (draft == null || !state.value.idle) {
            if (uri != null) {
                viewModelScope.launch(Dispatchers.IO) { removeUnwrittenDocument(uri) }
                message("照片已切换或编辑状态已失效，请重新导出")
            }
            return
        }
        work("正在保存照片…", "保存失败", {
            val file = Files.createTempFile(workspace.toPath(), "export-", ".${draft.format.extension}").toFile()
            try {
                store.stage(draft, file)
                if (gallery) store.saveToGallery(file, draft) else store.copyToUri(file, checkNotNull(uri))
            } catch (error: Exception) {
                if (uri != null) removeUnwrittenDocument(uri)
                throw error
            } finally {
                file.delete()
            }
        }) { message(if (gallery) "已保存到图库的「照片留声机」相册" else "已保存留声照片") }
    }

    private fun removeUnwrittenDocument(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
    }

    fun share() {
        val draft = state.value.draft ?: return
        work("正在生成分享文件…", "无法生成分享文件", {
            val shared = File(context.cacheDir, "shared").apply { mkdirs() }
            // Keep exported files available after the chooser closes so receivers can finish copying.
            val oldest = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            shared.listFiles()?.filter { it.lastModified() < oldest }?.forEach { it.deleteRecursively() }
            val directory = Files.createTempDirectory(shared.toPath(), "photo-").toFile()
            val file = File(directory, draft.exportName())
            try {
                store.stage(draft, file)
                file
            } catch (error: Exception) {
                directory.deleteRecursively()
                throw error
            }
        }) { event.trySend(Event.Share(it, draft.format.mime)) }
    }

    private fun replaceDraft(draft: PhotoDraft) {
        val old = state.value.draft
        state.update { it.copy(draft = draft, message = draft.warning.orEmpty()) }
        if (old != null && old.directory != draft.directory) deleteLater(old.directory)
    }

    private fun deleteLater(directory: File) {
        viewModelScope.launch(Dispatchers.IO) { directory.deleteRecursively() }
    }

    private fun report(prefix: String, error: Exception) {
        android.util.Log.e("PhotoPhonograph", prefix, error)
        val detail = (error as? IOException)?.message?.takeIf { it.any { char -> char in '\u4e00'..'\u9fff' } }
        message(detail?.let { "$prefix。$it" } ?: prefix)
    }

    private fun <T> work(
        label: String,
        errorMessage: String,
        task: suspend CoroutineScope.() -> T,
        onError: () -> Unit = {},
        onSuccess: (T) -> Unit,
    ) {
        if (!state.value.idle) return
        state.update { it.copy(busy = label, message = "") }
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO, task)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                state.update { it.copy(busy = null) }
                onError()
                report(errorMessage, error)
                return@launch
            }
            state.update { it.copy(busy = null) }
            onSuccess(result)
        }
    }

    override fun onCleared() {
        recorder?.let { active ->
            runCatching { active.finish() }
            recorder = null
        }
        // The Activity may finish while an IO operation is unwinding.
        val job = viewModelScope.coroutineContext[kotlinx.coroutines.Job]
        if (job == null) workspace.deleteRecursively()
        else job.invokeOnCompletion { workspace.deleteRecursively() }
    }
}
