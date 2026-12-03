package com.photophonograph.app.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import com.photophonograph.app.R
import com.photophonograph.app.data.photo.PhotoContainer
import com.photophonograph.app.utils.ResourceIOException
import java.io.File
import java.nio.ByteOrder

internal class MicrophoneRecording private constructor(
    private val recorder: MediaRecorder,
    val file: File,
) {
    var onLimit: (() -> Unit)? = null
    var onError: (() -> Unit)? = null

    init {
        recorder.setOnInfoListener { _, event, _ ->
            if (event == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) onLimit?.invoke()
        }
        recorder.setOnErrorListener { _, _, _ -> onError?.invoke() }
    }

    fun finish() {
        try {
            recorder.stop()
        } finally {
            recorder.release()
        }
    }

    companion object {
        @Suppress("DEPRECATION")
        fun start(context: Context, destination: File): MicrophoneRecording {
            val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
            try {
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioChannels(1)
                recorder.setAudioEncodingBitRate(48_000)
                recorder.setMaxFileSize(PhotoContainer.MAX_AUDIO - 1024 * 1024)
                recorder.setOutputFile(destination.absolutePath)
                recorder.prepare()
                recorder.start()
                return MicrophoneRecording(recorder, destination)
            } catch (error: Exception) {
                recorder.release()
                destination.delete()
                throw error
            }
        }
    }
}

internal object Audio {
    fun durationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            return retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 } ?: throw ResourceIOException(R.string.audio_empty_or_unplayable)
        } finally {
            retriever.release()
        }
    }

    fun decodeMono(file: File, checkCancelled: () -> Unit = {}, accept: (FloatArray, Int) -> Unit) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw ResourceIOException(R.string.audio_track_missing)
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw ResourceIOException(R.string.invalid_audio_format)
            val decoder = MediaCodec.createDecoderByType(mime)
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                decode(extractor, decoder, format, checkCancelled, accept)
            } finally {
                decoder.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun decode(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        inputFormat: MediaFormat,
        checkCancelled: () -> Unit,
        accept: (FloatArray, Int) -> Unit,
    ) {
        var format = inputFormat
        var inputEnded = false
        val info = MediaCodec.BufferInfo()
        var lastProgress = SystemClock.elapsedRealtime()
        while (true) {
            checkCancelled()
            if (!inputEnded) {
                val index = decoder.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer = checkNotNull(decoder.getInputBuffer(index))
                    val count = extractor.readSampleData(buffer, 0)
                    if (count < 0) {
                        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        decoder.queueInputBuffer(index, 0, count, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                    lastProgress = SystemClock.elapsedRealtime()
                }
            }

            val index = decoder.dequeueOutputBuffer(info, 10_000)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    format = decoder.outputFormat
                    lastProgress = SystemClock.elapsedRealtime()
                }
                index >= 0 -> {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val buffer = checkNotNull(decoder.getOutputBuffer(index)).order(ByteOrder.nativeOrder())
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (channels !in 1..8 || rate <= 0) throw ResourceIOException(R.string.invalid_audio_sampling)
                            val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            } else {
                                AudioFormat.ENCODING_PCM_16BIT
                            }
                            val samples = when (encoding) {
                                AudioFormat.ENCODING_PCM_16BIT -> FloatArray(buffer.remaining() / (2 * channels)) {
                                    var sum = 0
                                    repeat(channels) { sum += buffer.short }
                                    sum / (32768f * channels)
                                }
                                AudioFormat.ENCODING_PCM_FLOAT -> FloatArray(buffer.remaining() / (4 * channels)) {
                                    var sum = 0f
                                    repeat(channels) { sum += buffer.float }
                                    sum / channels
                                }
                                else -> throw ResourceIOException(R.string.unsupported_pcm)
                            }
                            if (samples.isNotEmpty()) accept(samples, rate)
                        }
                    } finally {
                        decoder.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    lastProgress = SystemClock.elapsedRealtime()
                }
            }
            if (SystemClock.elapsedRealtime() - lastProgress > 5000) throw ResourceIOException(R.string.audio_decode_timeout)
        }
    }
}
