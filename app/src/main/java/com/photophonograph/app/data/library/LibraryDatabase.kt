package com.photophonograph.app.data.library

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.Update
import androidx.room.Transaction
import com.photophonograph.app.R
import com.photophonograph.app.data.photo.PhotoFormat
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "photos", indices = [Index("imageFingerprint")])
internal data class LibraryPhoto(
    @PrimaryKey val id: String,
    val name: String,
    val format: PhotoFormat,
    val imageName: String,
    val createdAt: Long,
    val updatedAt: Long,
    @ColumnInfo(name = "audioId") val legacyAudioId: String? = null,
    @ColumnInfo(name = "draftAudioName") val legacyDraftAudioName: String? = null,
    @ColumnInfo(name = "durationMs") val legacyDurationMs: Long = 0,
    @ColumnInfo(name = "transcript") val legacyTranscript: String = "",
    @ColumnInfo(name = "transcriptStatus") val legacyTranscriptStatus: TranscriptStatus = TranscriptStatus.PENDING,
    val pendingWork: String? = null,
    val warning: String? = null,
    val photoTakenAt: Long? = null,
    @ColumnInfo(name = "recordedAt") val legacyRecordedAt: Long? = null,
    val storedTracks: List<AudioTrack>? = null,
    val storedCaption: PhotoCaption? = null,
    val imageFingerprint: String? = null,
) {
    val tracks: List<AudioTrack>
        get() = storedTracks ?: legacyAudioId?.let {
            listOf(AudioTrack(it, 1, legacyDurationMs, legacyRecordedAt, legacyTranscriptStatus,
                PhotoCaption(legacyTranscript), legacyDraftAudioName))
        }.orEmpty()
    val hasAudio get() = tracks.isNotEmpty()
    val standaloneCaption get() = storedCaption ?: PhotoCaption(legacyTranscript)
    val hasPendingTranscription get() = tracks.any { it.status == TranscriptStatus.PENDING }

    fun exportName(context: Context, extension: String = format.extension) =
        context.getString(R.string.phonograph_export_filename, name.substringBeforeLast('.', name), extension)

    fun withTracks(tracks: List<AudioTrack>) = copy(
        storedTracks = tracks, storedCaption = null, legacyAudioId = null, legacyDraftAudioName = null,
        legacyDurationMs = 0, legacyTranscript = "", legacyTranscriptStatus = TranscriptStatus.PENDING,
        legacyRecordedAt = null,
    )
}

@Dao
internal interface LibraryDao {
    @Query("SELECT * FROM photos ORDER BY updatedAt DESC, createdAt DESC, id ASC")
    fun observePhotos(): Flow<List<LibraryPhoto>>

    @Query("SELECT * FROM photos")
    suspend fun list(): List<LibraryPhoto>

    @Query("SELECT * FROM photos WHERE id = :id")
    suspend fun find(id: String): LibraryPhoto?

    @Query("SELECT * FROM photos WHERE imageFingerprint = :fingerprint ORDER BY createdAt, id LIMIT 1")
    suspend fun findByImageFingerprint(fingerprint: String): LibraryPhoto?

    @Query("SELECT * FROM photos WHERE imageFingerprint IS NULL AND format = :format ORDER BY createdAt, id")
    suspend fun withoutImageFingerprint(format: PhotoFormat): List<LibraryPhoto>

    @Insert
    suspend fun insert(photo: LibraryPhoto)

    @Update
    suspend fun update(photo: LibraryPhoto)

    @Update
    suspend fun update(photos: List<LibraryPhoto>)

    @Transaction
    suspend fun deletePhotos(ids: Set<String>) {
        ids.chunked(900).forEach { deleteChunk(it) }
    }

    @Query("DELETE FROM photos WHERE id IN (:ids)")
    suspend fun deleteChunk(ids: List<String>)
}

@Database(entities = [LibraryPhoto::class], version = 4, exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4)])
@TypeConverters(PhotoMetadataConverters::class)
internal abstract class LibraryDatabase : RoomDatabase() {
    abstract fun photos(): LibraryDao
}
