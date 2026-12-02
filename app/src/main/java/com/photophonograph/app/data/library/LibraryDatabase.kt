package com.photophonograph.app.data.library

import androidx.room.AutoMigration
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update
import com.photophonograph.app.data.photo.PhotoFormat
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "photos")
internal data class LibraryPhoto(
    @PrimaryKey val id: String,
    val name: String,
    val format: PhotoFormat,
    val imageName: String,
    val createdAt: Long,
    val updatedAt: Long,
    val audioId: String? = null,
    val draftAudioName: String? = null,
    val durationMs: Long = 0,
    val transcript: String = "",
    val transcriptStatus: TranscriptStatus = TranscriptStatus.PENDING,
    val pendingWork: String? = null,
    val warning: String? = null,
    val photoTakenAt: Long? = null,
    val recordedAt: Long? = null,
) {
    val hasAudio get() = audioId != null
    fun exportName() = name.substringBeforeLast('.', name) + "-留声." + format.extension
}

@Dao
internal interface LibraryDao {
    @Query("SELECT * FROM photos ORDER BY updatedAt DESC, createdAt DESC, id ASC")
    fun observePhotos(): Flow<List<LibraryPhoto>>

    @Query("SELECT * FROM photos")
    suspend fun list(): List<LibraryPhoto>

    @Query("SELECT * FROM photos WHERE id = :id")
    suspend fun find(id: String): LibraryPhoto?

    @Insert
    suspend fun insert(photo: LibraryPhoto)

    @Update
    suspend fun update(photo: LibraryPhoto)

    @Query("DELETE FROM photos WHERE id = :id")
    suspend fun delete(id: String)
}

@Database(entities = [LibraryPhoto::class], version = 2, exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)])
internal abstract class LibraryDatabase : RoomDatabase() {
    abstract fun photos(): LibraryDao
}
