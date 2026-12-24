package com.photophonograph.app.data.library

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.photophonograph.app.R
import com.photophonograph.app.audio.Audio
import com.photophonograph.app.data.photo.PhotoContainer
import com.photophonograph.app.data.photo.PhotoFormat
import com.photophonograph.app.data.photo.StaticPhoto
import com.photophonograph.app.utils.ResourceIOException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.UUID
import org.json.JSONException
import org.json.JSONObject

internal data class PhotoDraft(
    val directory: File,
    val image: File,
    val format: PhotoFormat,
    val preview: Bitmap,
    val name: String,
    val recordings: List<TrackRecording> = emptyList(),
    val warning: String? = null,
    val photoTakenAt: Long? = null,
) {
    fun exportName(context: Context) = context.getString(R.string.phonograph_export_filename, name.substringBeforeLast('.', name), format.extension)
}

internal class PhotoStore(private val context: Context) {
    sealed interface Import {
        data class Ready(val draft: PhotoDraft) : Import
        data class NeedsStaticCopy(val directory: File, val image: File, val format: PhotoFormat, val name: String) : Import
    }

    fun import(uri: Uri, workspace: File, filename: String? = null, requireContainer: Boolean = false): Import {
        val stream = context.contentResolver.openInputStream(uri) ?: throw ResourceIOException(R.string.read_selected_file_failed)
        return stream.use { import(uri, workspace, it, filename, requireContainer) }
    }

    fun import(
        uri: Uri, workspace: File, stream: InputStream, filename: String? = null, requireContainer: Boolean = false,
    ): Import {
        val directory = Files.createTempDirectory(workspace.toPath(), "draft-").toFile()
        try {
            val name = filename ?: displayName(uri) ?: newPhotoName(context)
            val phonographFile = requireContainer || name.endsWith(".pph", ignoreCase = true)
            val source = File(directory, "source")
            val input = stream.buffered()
            if (phonographFile) {
                try {
                    PhotoFormat.checkHeader(input)
                } catch (error: ResourceIOException) {
                    throw ResourceIOException(R.string.invalid_phonograph_file, error)
                }
            }
            source.outputStream().buffered().use { input.copyTo(it) }
            val opened = PhotoContainer.open(source, directory)
            if (phonographFile && opened.payload == null) throw ResourceIOException(R.string.invalid_phonograph_file)
            if (opened.image != source) source.delete()
            if (!StaticPhoto.isStatic(opened.image, opened.format)) {
                return Import.NeedsStaticCopy(directory, opened.image, opened.format, name)
            }
            val draft = draftFrom(directory, opened, name)
            if (phonographFile && draft.recordings.isEmpty()) {
                draft.preview.recycle()
                throw ResourceIOException(R.string.invalid_phonograph_file)
            }
            return Import.Ready(draft)
        } catch (error: Exception) {
            directory.deleteRecursively()
            throw error
        }
    }

    fun staticCopy(pending: Import.NeedsStaticCopy): PhotoDraft {
        val photo = decode(pending.image, 4096)
        try {
            if (Build.VERSION.SDK_INT >= 34) photo.gainmap = null
            val image = File(pending.directory, "static.${pending.format.extension}")
            val compression = when (pending.format) {
                PhotoFormat.JPEG -> Bitmap.CompressFormat.JPEG
                PhotoFormat.PNG -> Bitmap.CompressFormat.PNG
            }
            image.outputStream().buffered().use {
                if (!photo.compress(compression, 95, it)) throw ResourceIOException(R.string.create_static_photo_failed)
            }
            val draft = draftFrom(pending.directory, PhotoContainer.Opened(image, pending.format, null), pending.name)
                .copy(photoTakenAt = photoTakenAt(pending.image))
            pending.image.delete()
            return draft
        } finally {
            photo.recycle()
        }
    }

    private fun draftFrom(directory: File, opened: PhotoContainer.Opened, name: String): PhotoDraft {
        val draft = PhotoDraft(directory, opened.image, opened.format, decode(opened.image, 1600), name,
            warning = opened.warningRes?.let(context::getString), photoTakenAt = photoTakenAt(opened.image))
        val payload = opened.payload ?: return draft
        val manifest = readJson(payload.manifest)
        val captions = readJson(payload.transcript)
        var missingCaption = false
        val recordings = payload.audio.mapNotNull { (number, audio) ->
            val duration = try {
                Audio.durationMs(audio)
            } catch (_: Exception) {
                audio.delete()
                return@mapNotNull null
            }
            val info = manifest?.forTrack(number)
            val caption = try {
                captions?.forTrack(number)?.let(PhotoCaption::fromJson)
            } catch (_: JSONException) {
                null
            }
            if (caption == null || info == null) missingCaption = true
            val status = if (caption == null) TranscriptStatus.PENDING
                else TranscriptStatus.fromJson(info?.optString("transcriptStatus").orEmpty())
            val track = AudioTrack(
                UUID.randomUUID().toString(), number, duration, info?.optLong("recordedAt")?.takeIf { it > 0 },
                status, caption ?: PhotoCaption(),
            )
            TrackRecording(track, audio)
        }
        return draft.copy(
            recordings = recordings,
            photoTakenAt = manifest?.optLong("photoTakenAt", Long.MIN_VALUE)?.takeUnless { it == Long.MIN_VALUE }
                ?: draft.photoTakenAt,
            warning = when {
                recordings.isEmpty() -> context.getString(R.string.original_without_audio)
                recordings.size < payload.audio.size -> context.getString(R.string.partial_audio_unplayable)
                missingCaption -> context.getString(R.string.caption_unreadable_audio_playable)
                else -> draft.warning
            },
        )
    }

    private fun readJson(data: ByteArray) = try {
        JSONObject(data.toString(Charsets.UTF_8))
    } catch (_: JSONException) {
        null
    }

    private fun JSONObject.forTrack(number: Int): JSONObject? {
        val tracks = optJSONObject("tracks") ?: return takeIf { number == 1 }
        return tracks.optJSONObject(number.toString())
    }

    fun stage(
        image: File,
        recordings: List<TrackRecording>,
        destination: File,
        photoTakenAt: Long?,
    ) {
        if (recordings.isEmpty()) throw ResourceIOException(R.string.record_before_export)
        val first = recordings.first().track
        val (transcript, manifest) = if (recordings.size == 1 && first.number == 1) {
            first.caption.toJson().put("language", "zh-CN").put("position", "top") to trackManifest(first)
        } else {
            val captions = JSONObject()
            val tracks = JSONObject()
            recordings.forEach { (track, _) ->
                val number = track.number.toString()
                captions.put(number, track.caption.toJson())
                tracks.put(number, trackManifest(track))
            }
            JSONObject().put("language", "zh-CN").put("tracks", captions) to JSONObject().put("tracks", tracks)
        }
        manifest.put("photoTakenAt", photoTakenAt)
        PhotoContainer.write(
            image,
            PhotoContainer.Payload(recordings.associate { it.track.number to it.audio },
                transcript.toString().toByteArray(), manifest.toString().toByteArray()),
            destination,
        )
        PhotoContainer.verify(destination)
    }

    private fun trackManifest(track: AudioTrack) = JSONObject()
        .put("durationMs", track.durationMs)
        .put("transcriptStatus", track.status.name.lowercase())
        .put("recordedAt", track.recordedAt)

    fun saveToGallery(file: File, draft: PhotoDraft): Uri = saveToGallery(file, draft.format, draft.exportName(context))

    fun saveToGallery(file: File, format: PhotoFormat, name: String): Uri {
        check(Build.VERSION.SDK_INT >= 29)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, format.mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, context.getString(R.string.gallery_directory, context.getString(R.string.app_name)))
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw ResourceIOException(R.string.create_gallery_file_failed)
        try {
            copyToUri(file, uri)
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1) throw ResourceIOException(R.string.publish_to_gallery_failed)
            return uri
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    fun copyToUri(file: File, uri: Uri) {
        val target = context.contentResolver.openOutputStream(uri, "w") ?: throw ResourceIOException(R.string.write_target_file_failed)
        target.use { output -> file.inputStream().use { it.copyTo(output) } }
    }

    fun decode(image: File, maxSide: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(image)) { decoder, info, _ ->
            val (width, height) = info.size.let { it.width to it.height }
            val side = maxOf(width, height)
            if (side > maxSide) {
                decoder.setTargetSize(
                    (width.toLong() * maxSide / side).toInt().coerceAtLeast(1),
                    (height.toLong() * maxSide / side).toInt().coerceAtLeast(1),
                )
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setOnPartialImageListener { false }
        }

    fun photoTakenAt(image: File): Long? {
        return try {
            val exif = ExifInterface(image)
            val original = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.trim() ?: return null
            val local = LocalDateTime.parse(
                original.take(10).replace('-', ':') + original.drop(10), exifDateFormat,
            )
            val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
                ?.let { runCatching { ZoneOffset.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
            local.atZone(offset).toInstant().toEpochMilli()
        } catch (_: IOException) {
            null
        } catch (_: DateTimeException) {
            null
        }
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?.replace(Regex("""[/\\\p{Cntrl}]"""), "_")
                ?.take(100)?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    companion object {
        private val exifDateFormat = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT)

        private fun newPhotoName(context: Context): String =
            context.getString(R.string.generated_photo_filename, LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")))
    }
}
