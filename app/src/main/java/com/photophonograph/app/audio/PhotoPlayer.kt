package com.photophonograph.app.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import com.photophonograph.app.data.library.PhotoLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal const val DEFAULT_SEEK_SPEED = 2f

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
    private var ready = false
    private var startPosition: Long? = null
    private var speed = 1f
    var atEnd = false
        private set
    var hasStarted = false
        private set
    val loading get() = !ready && (preparation?.isActive == true || player != null)
    val playing get() = ready && player?.isPlaying == true
    val position: Long get() = if (ready) player?.currentPosition?.toLong() ?: 0 else startPosition ?: 0

    data class State(val position: Long, val playing: Boolean, val hasStarted: Boolean, val atEnd: Boolean)

    fun snapshot() = State(position, playing || (loading && autoPlay), hasStarted, atEnd)

    fun restore(photoId: String, audioId: String, state: State) {
        hasStarted = state.hasStarted
        atEnd = state.atEnd
        if (state.atEnd) {
            refresh()
        } else if (state.playing || state.hasStarted || state.position > 0) {
            jump(photoId, audioId, state.position, state.playing)
        }
    }

    fun toggle(photoId: String, audioId: String) {
        if (loading) return
        val loaded = player
        if (ready && loaded != null) {
            if (loaded.isPlaying) loaded.pause()
            else {
                if (atEnd || position >= loaded.duration) loaded.seekTo(0L, MediaPlayer.SEEK_CLOSEST)
                atEnd = false
                startNormally(loaded)
            }
            refresh()
            return
        }
        atEnd = false
        prepare(photoId, audioId, play = true)
    }

    fun jump(photoId: String, audioId: String, positionMs: Long, play: Boolean) {
        val audio = player
        pause()
        if (ready && audio != null) {
            atEnd = positionMs >= audio.duration
            audio.seekTo(positionMs.coerceAtMost(audio.duration.toLong()), MediaPlayer.SEEK_CLOSEST)
            if (play && !atEnd) startNormally(audio)
            refresh()
        } else {
            startPosition = positionMs
            if (!loading) prepare(photoId, audioId, play)
        }
    }

    fun speedUp(rate: Float): Boolean {
        val audio = player ?: return false
        if (!playing) return false
        return try {
            setSpeed(audio, rate)
            true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    private fun setSpeed(audio: MediaPlayer, rate: Float) {
        audio.playbackParams = PlaybackParams().setSpeed(rate).setPitch(1f)
            .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_MUTE)
        speed = rate
    }

    private fun startNormally(audio: MediaPlayer) {
        if (speed != 1f) setSpeed(audio, 1f)
        audio.start()
        hasStarted = true
    }

    private fun prepare(photoId: String, audioId: String, play: Boolean) {
        autoPlay = play
        preparation = scope.launch {
            try {
                val file = library.openAudio(photoId, audioId)
                snapshot = file
                val audio = MediaPlayer()
                player = audio
                audio.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                audio.setDataSource(file.file.absolutePath)
                audio.setOnPreparedListener {
                    if (it === player) {
                        ready = true
                        startPosition?.let { position ->
                            atEnd = position >= it.duration
                            it.seekTo(position.coerceAtMost(it.duration.toLong()), MediaPlayer.SEEK_CLOSEST)
                        }
                        startPosition = null
                        if (autoPlay && !atEnd) startNormally(it)
                        refresh()
                    }
                }
                audio.setOnCompletionListener {
                    if (it === player) {
                        atEnd = true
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
        startPosition = null
        speed = 1f
        atEnd = false
        hasStarted = false
        snapshot?.close()
        snapshot = null
    }

    private fun fail() {
        release()
        refresh()
        reportError()
    }
}
