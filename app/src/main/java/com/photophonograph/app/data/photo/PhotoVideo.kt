package com.photophonograph.app.data.photo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import com.photophonograph.app.data.library.PhotoCaption
import com.photophonograph.app.data.library.TrackRecording
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object PhotoVideo {
    const val MAX_SIDE = 720
    private const val FRAME_RATE = 15
    private const val MICROS_PER_SECOND = 1_000_000L

    suspend fun write(photo: Bitmap, recording: TrackRecording, output: File) {
        val context = currentCoroutineContext()
        val frame = drawFrame(photo, recording.track.caption)
        try {
            val audio = MediaExtractor()
            try {
                audio.setDataSource(recording.audio.absolutePath)
                val track = (0 until audio.trackCount).first {
                    audio.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
                }
                val audioFormat = audio.getTrackFormat(track)
                audio.selectTrack(track)
                val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                    audioFormat.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 }
                } else null
                encode(frame, audio, audioFormat, durationUs ?: recording.track.durationMs * 1_000, output, context)
            } finally {
                audio.release()
            }
        } finally {
            frame.recycle()
        }
    }

    private fun encode(
        frame: Bitmap, audio: MediaExtractor, audioFormat: MediaFormat, durationUs: Long, output: File, context: CoroutineContext,
    ) {
        check(durationUs > 0 && audio.sampleTime >= 0)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, frame.width, frame.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_600_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val encoder = configureEncoder(format)
        try {
            val input = encoder.createInputSurface()
            try {
                encoder.start()
                VideoSurface().use { surface ->
                    surface.prepare(input, frame)
                    val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        writeTracks(encoder, surface, muxer, audio, audioFormat, durationUs, context)
                        muxer.stop()
                    } finally {
                        runCatching { muxer.release() }
                    }
                }
            } finally {
                input.release()
            }
        } finally {
            encoder.release()
        }
    }

    private fun configureEncoder(format: MediaFormat): MediaCodec {
        // Some vendor AVC encoders reject surface input even for a supported frame size.
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        var rejected: IllegalArgumentException? = null
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder || mime !in info.supportedTypes) continue
            val encoder = MediaCodec.createByCodecName(info.name)
            try {
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return encoder
            } catch (error: IllegalArgumentException) {
                rejected = error
                encoder.release()
            } catch (error: Exception) {
                encoder.release()
                throw error
            }
        }
        throw rejected ?: java.io.IOException("No AVC encoder available")
    }

    private fun writeTracks(
        encoder: MediaCodec, surface: VideoSurface, muxer: MediaMuxer,
        audio: MediaExtractor, audioFormat: MediaFormat, durationUs: Long, context: CoroutineContext,
    ) {
        val audioTrack = muxer.addTrack(audioFormat)
        val audioStart = audio.sampleTime
        var audioBuffer = ByteBuffer.allocateDirect(64 * 1024)
        val audioInfo = MediaCodec.BufferInfo()
        fun writeAudioThrough(timeUs: Long) {
            while (audio.sampleTime >= 0 && audio.sampleTime - audioStart <= timeUs) {
                context.ensureActive()
                val size = Math.toIntExact(audio.sampleSize)
                if (size > audioBuffer.capacity()) audioBuffer = ByteBuffer.allocateDirect(size)
                audioBuffer.clear()
                check(audio.readSampleData(audioBuffer, 0) == size)
                audioInfo.set(0, size, audio.sampleTime - audioStart, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(audioTrack, audioBuffer, audioInfo)
                audio.advance()
            }
        }

        var videoTrack = -1
        var hasVideoSamples = false
        var frameIndex = 0L
        var inputFinished = false
        var lastOutput = SystemClock.elapsedRealtime()
        val info = MediaCodec.BufferInfo()
        while (true) {
            context.ensureActive()
            val timeUs = frameIndex * MICROS_PER_SECOND / FRAME_RATE
            if (timeUs < durationUs) {
                surface.draw(timeUs)
                frameIndex++
            } else if (!inputFinished) {
                encoder.signalEndOfInputStream()
                inputFinished = true
            }
            var timeoutUs = 10_000L
            while (true) {
                context.ensureActive()
                val index = encoder.dequeueOutputBuffer(info, timeoutUs)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    check(SystemClock.elapsedRealtime() - lastOutput < 10_000) { "Video encoder stopped producing output" }
                    break
                }
                lastOutput = SystemClock.elapsedRealtime()
                timeoutUs = 0
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    videoTrack = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                } else if (index >= 0) {
                    val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            writeAudioThrough(info.presentationTimeUs)
                            muxer.writeSampleData(videoTrack, checkNotNull(encoder.getOutputBuffer(index)), info)
                            hasVideoSamples = true
                        }
                    } finally {
                        encoder.releaseOutputBuffer(index, false)
                    }
                    if (ended) {
                        check(hasVideoSamples)
                        // Give the final still frame an explicit end time so it lasts until the recording ends.
                        info.set(0, 0, durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        muxer.writeSampleData(videoTrack, ByteBuffer.allocateDirect(1), info)
                        writeAudioThrough(Long.MAX_VALUE)
                        return
                    }
                }
            }
        }
    }

    private fun drawFrame(photo: Bitmap, caption: PhotoCaption): Bitmap {
        // A multiple of 16 also works with encoders that require aligned dimensions.
        val width = ((photo.width + 15) / 16 * 16).coerceAtLeast(176)
        val height = ((photo.height + 15) / 16 * 16).coerceAtLeast(176)
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frame)
        canvas.drawColor(Color.BLACK)
        val left = (width - photo.width) / 2f
        val top = (height - photo.height) / 2f
        canvas.drawBitmap(photo, null, RectF(left, top, left + photo.width, top + photo.height), Paint(Paint.FILTER_BITMAP_FLAG))
        if (caption.text.isNotBlank()) drawCaption(canvas, caption)
        return frame
    }

    private fun drawCaption(canvas: Canvas, caption: PhotoCaption) {
        val margin = 8f
        val padding = 8f
        val areaWidth = canvas.width - 2 * margin
        val areaHeight = canvas.height - 2 * margin
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (minOf(areaWidth, areaHeight) * 0.042f).coerceIn(13f, 26f)
        }
        val lineHeight = paint.fontSpacing
        val bounds = caption.bounds
        val width = (areaWidth * (bounds?.width ?: 1f)).coerceIn(80f, areaWidth)
        val height = (areaHeight * (bounds?.height ?: 0.4f)).coerceIn(lineHeight + 2 * padding, areaHeight)
        val textWidth = (width - 2 * padding).roundToInt()
        val layout = StaticLayout.Builder.obtain(caption.text, 0, caption.text.length, paint, textWidth)
            .setIncludePad(false)
            .setMaxLines(((height - 2 * padding) / lineHeight).toInt().coerceAtLeast(1))
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        val boxHeight = layout.height + 2 * padding
        val x = margin + (areaWidth * (bounds?.left ?: 0f)).coerceIn(0f, areaWidth - width)
        val y = margin + (areaHeight * (bounds?.top ?: 1f)).coerceIn(0f, (areaHeight - boxHeight).coerceAtLeast(0f))
        canvas.save()
        val rotation = bounds?.rotation ?: 0f
        val transform = CaptionTransform.fit(rotation, x - margin, y - margin, width, boxHeight, areaWidth, areaHeight)
        canvas.translate(transform.dx, transform.dy)
        canvas.scale(transform.scale, transform.scale, x + width / 2f, y + boxHeight / 2f)
        canvas.rotate(rotation, x + width / 2f, y + boxHeight / 2f)
        canvas.drawRoundRect(x, y, x + width, y + boxHeight, 8f, 8f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE8212724.toInt()
        })
        canvas.translate(x + padding, y + padding)
        layout.draw(canvas)
        canvas.restore()
    }
}
