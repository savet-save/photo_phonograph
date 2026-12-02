package com.photophonograph.app

import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class PhotoPlayer(
    private val library: PhotoLibrary,
    private val scope: CoroutineScope,
    private val refresh: () -> Unit,
    private val reportError: () -> Unit,
) {
    private var preparation: Job? = null
    private var snapshot: PhotoLibrary.AudioSnapshot? = null
    private var player: MediaPlayer? = null
    private var autoPlay = false
    var ready = false
        private set
    val loading get() = !ready && (preparation?.isActive == true || player != null)
    val playing get() = ready && player?.isPlaying == true
    val position get() = if (ready) player?.currentPosition ?: 0 else 0

    fun toggle(photo: LibraryPhoto) {
        if (loading) return
        val loaded = player
        if (ready && loaded != null) {
            if (loaded.isPlaying) loaded.pause() else loaded.start()
            refresh()
            return
        }
        val audioId = photo.audioId ?: return
        autoPlay = true
        preparation = scope.launch {
            try {
                val file = library.openAudio(photo.id, audioId)
                snapshot = file
                val audio = MediaPlayer()
                player = audio
                audio.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                audio.setDataSource(file.file.absolutePath)
                audio.setOnPreparedListener {
                    if (it === player) {
                        ready = true
                        if (autoPlay) it.start()
                        refresh()
                    }
                }
                audio.setOnCompletionListener {
                    if (it === player) {
                        seek(0)
                        refresh()
                    }
                }
                audio.setOnErrorListener { failed, _, _ ->
                    if (failed === player) fail()
                    true
                }
                audio.prepareAsync()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                fail()
            }
        }
        refresh()
    }

    fun seek(milliseconds: Int) {
        if (ready) player?.seekTo(milliseconds.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    fun pause() {
        autoPlay = false
        if (playing) player?.pause()
    }

    fun release() {
        autoPlay = false
        preparation?.cancel()
        preparation = null
        player?.release()
        player = null
        ready = false
        snapshot?.close()
        snapshot = null
    }

    private fun fail() {
        release()
        refresh()
        reportError()
    }
}
