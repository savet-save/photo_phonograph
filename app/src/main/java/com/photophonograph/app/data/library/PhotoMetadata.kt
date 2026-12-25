package com.photophonograph.app.data.library

import androidx.room.TypeConverter
import com.photophonograph.app.data.photo.PhotoContainer
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal data class CaptionBounds(val left: Float, val top: Float, val width: Float, val height: Float, val rotation: Float = 0f) {
    fun toJson() = JSONObject().put("left", left).put("top", top).put("width", width).put("height", height)
        .apply { if (rotation != 0f) put("rotation", rotation) }

    companion object {
        fun fromJson(json: JSONObject?): CaptionBounds? {
            if (json == null) return null
            val left = json.optDouble("left").toFloat()
            val top = json.optDouble("top").toFloat()
            val width = json.optDouble("width").toFloat()
            val height = json.optDouble("height").toFloat()
            if (left !in 0f..1f || top !in 0f..1f || width !in 0f..1f || height !in 0f..1f ||
                width == 0f || height == 0f
            ) return null
            val rotation = json.optDouble("rotation", 0.0).toFloat().takeIf(Float::isFinite) ?: 0f
            return CaptionBounds(left, top, width, height, rotation % 360f)
        }
    }
}

internal data class PhotoCaption(
    val text: String = "",
    val title: String = "",
    val bounds: CaptionBounds? = null,
) {
    fun toJson() = JSONObject().put("text", text).put("title", title).put("bounds", bounds?.toJson())

    companion object {
        fun fromJson(json: JSONObject) = PhotoCaption(
            json.getString("text"), (json.opt("title") as? String).orEmpty(),
            CaptionBounds.fromJson(json.optJSONObject("bounds")),
        )
    }
}

internal data class AudioTrack(
    val id: String,
    val number: Int,
    val durationMs: Long,
    val recordedAt: Long?,
    val status: TranscriptStatus = TranscriptStatus.PENDING,
    val caption: PhotoCaption = PhotoCaption(),
    val draftAudioName: String? = null,
)

internal data class TrackRecording(val track: AudioTrack, val audio: File)

internal enum class TranscriptStatus {
    PENDING, RECOGNIZED, EDITED, FAILED;

    companion object {
        fun fromJson(value: String) = entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: PENDING
    }
}

internal class PhotoMetadataConverters {
    @TypeConverter
    fun encodeTracks(tracks: List<AudioTrack>?): String? = tracks?.let {
        JSONArray().apply {
            tracks.forEach { track ->
                put(track.caption.toJson()
                    .put("id", track.id)
                    .put("number", track.number)
                    .put("durationMs", track.durationMs)
                    .put("recordedAt", track.recordedAt)
                    .put("status", track.status.name)
                    .put("draftAudioName", track.draftAudioName))
            }
        }.toString()
    }

    @TypeConverter
    fun decodeTracks(value: String?): List<AudioTrack>? = value?.let {
        val tracks = JSONArray(it)
        List(tracks.length()) { index ->
            val track = tracks.getJSONObject(index)
            AudioTrack(
                track.getString("id"), track.getInt("number"), track.getLong("durationMs"),
                track.optLong("recordedAt").takeIf { date -> date > 0 },
                TranscriptStatus.fromJson(track.getString("status")), PhotoCaption.fromJson(track),
                track.optString("draftAudioName").takeIf(String::isNotEmpty),
            )
        }
    }

    @TypeConverter
    fun encodeCaption(caption: PhotoCaption?): String? = caption?.toJson()?.toString()

    @TypeConverter
    fun decodeCaption(value: String?): PhotoCaption? = value?.let { PhotoCaption.fromJson(JSONObject(it)) }
}

internal fun List<AudioTrack>.nextTrackNumber(): Int? =
    (1..PhotoContainer.MAX_TRACKS).firstOrNull { number -> none { it.number == number } }
