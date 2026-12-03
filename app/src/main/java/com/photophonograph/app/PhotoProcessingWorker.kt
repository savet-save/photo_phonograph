package com.photophonograph.app

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.photophonograph.app.audio.MandarinRecognizer
import com.photophonograph.app.data.library.TranscriptStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// WorkManager stores this qualified class name for queued work.
class PhotoProcessingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(PHOTO_ID) ?: return Result.failure()
        val request = inputData.getString(WORK_ID) ?: return Result.failure()
        val app = applicationContext as PhotoApp
        val library = app.library
        try {
            app.recognitionLock.withLock {
                val photo = library.pendingPhoto(id, request) ?: return Result.success()
                for (track in photo.tracks.filter { it.status == TranscriptStatus.PENDING }) {
                    if (library.pendingPhoto(id, request) == null) return Result.success()
                    val transcript = try {
                        library.openAudio(id, track.id).use { recording ->
                            withContext(Dispatchers.Default) {
                                MandarinRecognizer(app.assets).transcribe(recording.file) { ensureActive() }
                            }.replace(unknownWord, "").trim().takeIf { text -> text.any(Char::isLetterOrDigit) }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w("PhotoPhonograph", "Offline transcription failed", error)
                        null
                    } catch (error: LinkageError) {
                        Log.w("PhotoPhonograph", "Unable to load offline transcription", error)
                        null
                    }
                    library.saveTranscription(id, request, track.id, transcript)
                }
            }
            library.archive(id, request)
            return Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("PhotoPhonograph", "Internal photo archive could not be saved", error)
            return if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    companion object {
        internal const val PHOTO_ID = "photoId"
        internal const val WORK_ID = "workId"
        private val unknownWord = Regex("(?i)<unk>|(?<!\\w)unk>")
    }
}
