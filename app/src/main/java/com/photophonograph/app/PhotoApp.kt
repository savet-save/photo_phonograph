package com.photophonograph.app

import android.app.Application
import android.util.Log
import androidx.core.content.edit
import androidx.room.Room
import com.photophonograph.app.audio.CaptionNumberStyle
import com.photophonograph.app.data.library.LibraryDatabase
import com.photophonograph.app.data.library.PhotoCache
import com.photophonograph.app.data.library.PhotoLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

class PhotoApp : Application() {
    private val database by lazy { Room.databaseBuilder(this, LibraryDatabase::class.java, "library.db").build() }
    internal val cache by lazy { PhotoCache(cacheDir) }
    internal val library by lazy { PhotoLibrary(this, database.photos(), cache) }
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val recognitionLock = Mutex()
    private val transcriptionPreferences by lazy { getSharedPreferences("transcription", MODE_PRIVATE) }

    internal var captionNumberStyle: CaptionNumberStyle
        get() {
            val saved = transcriptionPreferences.getString("caption_number_style", null)
            return CaptionNumberStyle.entries.firstOrNull { it.name == saved } ?: CaptionNumberStyle.ARABIC
        }
        set(style) { transcriptionPreferences.edit { putString("caption_number_style", style.name) } }

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            try {
                library.reconcile()
            } catch (error: Exception) {
                Log.e("PhotoPhonograph", "Unable to restore pending library work", error)
            }
            try {
                library.installOnboardingPhoto()
            } catch (error: Exception) {
                Log.e("PhotoPhonograph", "Unable to add the onboarding photo", error)
            }
        }
    }
}
