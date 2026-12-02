package com.photophonograph.app.integration

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.NavHostFragment
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.k2fsa.sherpa.onnx.WaveReader
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.audio.Audio
import com.photophonograph.app.audio.MandarinRecognizer
import com.photophonograph.app.data.library.LibraryDatabase
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.PhotoStore
import com.photophonograph.app.data.library.TranscriptStatus
import com.photophonograph.app.data.photo.PhotoContainer
import com.photophonograph.app.data.photo.PhotoFormat
import com.photophonograph.app.data.photo.StaticPhoto
import com.photophonograph.app.ui.MainActivity
import com.photophonograph.app.ui.album.LibraryFragment
import com.photophonograph.app.ui.camera.CameraActivity
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.info.AboutFragment
import com.photophonograph.app.ui.info.ReleaseUpdateViewModel
import com.photophonograph.app.ui.info.SettingsFragment
import com.photophonograph.app.ui.viewer.FloatingPlayback
import com.photophonograph.app.ui.viewer.PhotoViewerFragment
import com.photophonograph.app.ui.viewer.ViewerView
import com.photophonograph.app.ui.viewer.ZoomPhotoView
import com.photophonograph.app.utils.audioTime
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {
    @get:Rule val temp = TemporaryFolder()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun runtimeMatchesExpectedAndroidVersionAndPageSize() {
        val sdk = Build.VERSION.SDK_INT
        val pageSize = Os.sysconf(OsConstants._SC_PAGESIZE)
        val arguments = InstrumentationRegistry.getArguments()

        assertTrue("Unable to read the runtime page size", pageSize > 0)
        arguments.getString("expectedSdk")?.let { assertEquals("Android API", it.toInt(), sdk) }
        arguments.getString("expectedPageSize")?.let { assertEquals("Page size", it.toLong(), pageSize) }
        Log.i("PhotoPhonographTest", "Runtime: API $sdk, page size $pageSize bytes")
    }

    @Test
    fun existingActivityComponentsAndSavedFragmentNamesStillResolve() {
        val app = instrumentation.targetContext
        val previousPackage = PhotoApp::class.java.name.substringBeforeLast('.')
        for (entryPoint in listOf(MainActivity::class.java, CameraActivity::class.java)) {
            val alias = ComponentName(app, "$previousPackage.${entryPoint.simpleName}")
            val component = app.packageManager.getActivityInfo(alias, 0)
            assertEquals(entryPoint.name, component.targetActivity)
        }
        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
            screen.onActivity { activity ->
                val navHost = activity.supportFragmentManager.findFragmentById(R.id.nav_host) as NavHostFragment
                val factory = navHost.childFragmentManager.fragmentFactory
                val destinations = listOf(LibraryFragment::class.java, SettingsFragment::class.java,
                    AboutFragment::class.java, PhotoViewerFragment::class.java)
                for (destination in destinations) {
                    val savedName = "$previousPackage.${destination.simpleName}"
                    assertEquals(destination, factory.instantiate(activity.classLoader, savedName).javaClass)
                }
            }
        }
    }

    @Test
    fun jpegAndPngWithZipStillDecodeAndPreservePixels() {
        val bitmap = Bitmap.createBitmap(224, 144, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(20, 90, 74))
        for (x in 64 until 144) {
            for (y in 32 until 96) bitmap.setPixel(x, y, Color.rgb(240, 212, 135))
        }
        val audio = temp.newFile("audio.m4a").apply {
            writeBytes(ByteArray(256 * 1024).also { java.util.Random(42).nextBytes(it) })
        }
        val transcript = """{"text":"一张照片，一段声音"}""".toByteArray()
        val payload = PhotoContainer.Payload(audio, transcript, """{"durationMs":13000,"transcriptStatus":"edited"}""".toByteArray())
        val store = PhotoStore(instrumentation.targetContext)

        for ((format, encoding) in listOf(PhotoFormat.JPEG to Bitmap.CompressFormat.JPEG, PhotoFormat.PNG to Bitmap.CompressFormat.PNG)) {
            val original = temp.newFile("original.${format.extension}")
            original.outputStream().use { assertTrue(bitmap.compress(encoding, 95, it)) }
            assertTrue(StaticPhoto.isStatic(original, format))
            val archived = temp.newFile("archived.${format.extension}")
            PhotoContainer.write(original, payload, archived)
            PhotoContainer.verify(archived)

            assertTrue("$format BitmapFactory changed pixels",
                BitmapFactory.decodeFile(original.path).sameAs(BitmapFactory.decodeFile(archived.path)))
            assertTrue("$format ImageDecoder changed pixels", decode(original).sameAs(decode(archived)))

            val reopened = PhotoContainer.open(archived, temp.newFolder())
            assertEquals(format, reopened.format)
            assertArrayEquals(original.readBytes(), reopened.image.readBytes())
            assertArrayEquals(audio.readBytes(), checkNotNull(reopened.payload).audio.readBytes())
            assertArrayEquals(transcript, reopened.payload.transcript)

            RandomAccessFile(archived, "rw").use {
                it.seek(it.length() - 20)
                it.writeInt(2)
            }
            val imported = store.import(Uri.fromFile(archived), temp.newFolder()) as PhotoStore.Import.Ready
            assertArrayEquals(original.readBytes(), imported.draft.image.readBytes())
            assertTrue("$format future version changed the preview", decode(original).sameAs(imported.draft.preview))
            assertNull(imported.draft.audio)
            assertNotNull(imported.draft.warning)
        }
    }

    @Test
    fun mandarinJniTranscribesAacAndReopensExport() {
        val wave = WaveReader.readWave(instrumentation.context.assets, "mandarin.wav")
        val audio = temp.newFile("mandarin.m4a")
        encodeAac(wave.samples, wave.sampleRate, audio)
        val app = instrumentation.targetContext
        val text = MandarinRecognizer(app.assets).transcribe(audio)
        Log.i("PhotoPhonographTest", "Mandarin sample transcription: $text")
        assertTrue("Expected Mandarin sentence, got <$text>", text.contains("我的研究"))

        val source = temp.newFile("sample.png")
        source.outputStream().use {
            val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        val store = PhotoStore(app)
        val original = (store.import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val export = temp.newFile("sample-export.png")
        val duration = Audio.durationMs(audio)
        val takenAt = 1_700_000_000_000L
        val recordedAt = takenAt + 3_600_000
        val draft = original.copy(audio = audio, durationMs = duration, transcript = text,
            transcriptStatus = TranscriptStatus.RECOGNIZED, photoTakenAt = takenAt, recordedAt = recordedAt)
        store.stage(draft, export)
        val reopened = (store.import(Uri.fromFile(export), temp.newFolder()) as PhotoStore.Import.Ready).draft
        assertEquals(text, reopened.transcript)
        assertEquals(duration, reopened.durationMs)
        assertEquals(TranscriptStatus.RECOGNIZED, reopened.transcriptStatus)
        assertEquals(takenAt, reopened.photoTakenAt)
        assertEquals(recordedAt, reopened.recordedAt)
        assertArrayEquals(audio.readBytes(), checkNotNull(reopened.audio).readBytes())
        assertArrayEquals(source.readBytes(), reopened.image.readBytes())

        val shared = Files.createTempDirectory(File(app.cacheDir, "shared").apply { mkdirs() }.toPath(), "test-").toFile()
        val gallery = Build.VERSION.SDK_INT >= 29
        val uri = if (gallery) {
            store.saveToGallery(export, draft)
        } else {
            val file = export.copyTo(File(shared, draft.exportName()))
            FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        }
        try {
            val exported = checkNotNull(app.contentResolver.openInputStream(uri)).use { it.readBytes() }
            assertArrayEquals(export.readBytes(), exported)
            val intent = Intent(Intent.ACTION_VIEW, uri, app, MainActivity::class.java)
                .setDataAndType(uri, "image/png")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ActivityScenario.launch<MainActivity>(intent).use { screen ->
                setCaptions(screen, true)
                untilDisplayed(screen, text)
                val playLabel = "播放 " + audioTime(duration)
                val buttonBounds = Rect()
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    val pager = activity.findViewById<View>(R.id.photo_pager)
                    val viewer = (play.parent as View).parent as View
                    val viewerBounds = Rect().also { assertTrue(viewer.getGlobalVisibleRect(it)) }
                    val pagerBounds = Rect().also { assertTrue(pager.getGlobalVisibleRect(it)) }
                    assertTrue(play.isEnabled)
                    assertEquals(playLabel, play.text.toString())
                    assertNull((play.parent as FloatingPlayback).progress)
                    assertTrue(play.getGlobalVisibleRect(buttonBounds))
                    assertEquals(viewerBounds.exactCenterX(), buttonBounds.exactCenterX(), 2f)
                    assertTrue("Playback should float inside the photo area", pagerBounds.contains(buttonBounds))
                    val location = IntArray(2).also(play::getLocationOnScreen)
                    buttonBounds.offsetTo(location[0], location[1])
                }
                val x = buttonBounds.exactCenterX()
                val y = buttonBounds.exactCenterY()
                val down = SystemClock.uptimeMillis()
                sendTouch(down, MotionEvent.ACTION_DOWN, y, x)
                sendTouch(down, MotionEvent.ACTION_MOVE, y, x + buttonBounds.width())
                untilDisplayed(screen, "定位预览", match = { it.startsWith("定位 ") })
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    assertNull((play.parent as FloatingPlayback).progress)
                }
                sendTouch(down, MotionEvent.ACTION_UP, y, x + buttonBounds.width())
                untilDisplayed(screen, playLabel)
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<MaterialButton>(R.id.photo_playback).performClick())
                }
                untilDisplayed(screen, "暂停", match = { it.startsWith("暂停 ") })
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    assertTrue("Playback ring should show the seek target", ((play.parent as FloatingPlayback).progress ?: 0f) > 0f)
                    assertTrue(play.performClick())
                    assertNull((play.parent as FloatingPlayback).progress)
                }
                val verticalOffset = buttonBounds.height() / 2f
                val forward = SystemClock.uptimeMillis()
                sendTouch(forward, MotionEvent.ACTION_DOWN, y, x)
                sendTouch(forward, MotionEvent.ACTION_MOVE, y - verticalOffset, x)
                untilDisplayed(screen, "快进定位", match = { it.startsWith("定位 ") && it != "定位 00:00" })
                sendTouch(forward, MotionEvent.ACTION_UP, y - verticalOffset, x)
                untilDisplayed(screen, playLabel)
                val rewind = SystemClock.uptimeMillis()
                sendTouch(rewind, MotionEvent.ACTION_DOWN, y, x)
                sendTouch(rewind, MotionEvent.ACTION_MOVE, y + verticalOffset, x)
                untilDisplayed(screen, "定位 00:00")
                sendTouch(rewind, MotionEvent.ACTION_UP, y + verticalOffset, x)
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.record_photo).performClick())
                }
                clickDialogButton("覆盖现有录音？", "新录音保存成功后会覆盖原录音和字幕。", "取消")
                untilDisplayed(screen, playLabel)
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.photo_more).performClick())
                }
                clickDialogButton("照片操作", "文件详情", "文件详情")
                clickDialogButton("文件详情", "录音长度", "关闭")
            }
        } finally {
            if (gallery) app.contentResolver.delete(uri, null, null)
            shared.deleteRecursively()
        }
    }

    @Test
    fun floatingControlsKeepThePhotoAreaInBothOrientations() {
        val app = instrumentation.targetContext
        instrumentation.runOnMainSync {
            for (portrait in listOf(true, false)) {
                val config = Configuration(app.resources.configuration).apply {
                    orientation = if (portrait) Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
                    screenWidthDp = if (portrait) 400 else 800
                    screenHeightDp = if (portrait) 800 else 400
                }
                val context = ContextThemeWrapper(app.createConfigurationContext(config), R.style.AppTheme)
                val viewer = ViewerView(context)
                val width = context.dp(config.screenWidthDp)
                val height = context.dp(config.screenHeightDp)
                viewer.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                )
                viewer.layout(0, 0, width, height)
                fun bounds(view: View) = Rect(0, 0, view.width, view.height).also {
                    viewer.offsetDescendantRectToMyCoords(view, it)
                }
                val photo = bounds(viewer.pager)
                val play = bounds(viewer.play.button)
                val record = bounds(viewer.record)
                val captions = bounds(viewer.captions)
                assertEquals(height, photo.bottom)
                assertTrue(photo.contains(play))
                assertTrue(photo.contains(record))
                assertEquals(width / 2f, play.exactCenterX(), 2f)
                assertTrue(record.left > play.right)
                if (portrait) assertTrue(captions.bottom <= photo.top)
                else assertTrue(captions.right <= photo.left)
            }
        }
    }

    @Test
    fun legacyLibraryMigratesAndJpegUsesCameraTimestamp() = runBlocking {
        val app = instrumentation.targetContext
        val dbFile = temp.newFile("library-v1.db")
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("""
                CREATE TABLE photos (
                    id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, format TEXT NOT NULL,
                    imageName TEXT NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL,
                    audioId TEXT, draftAudioName TEXT, durationMs INTEGER NOT NULL, transcript TEXT NOT NULL,
                    transcriptStatus TEXT NOT NULL, pendingWork TEXT, warning TEXT
                )
            """.trimIndent())
            db.execSQL("""
                INSERT INTO photos VALUES ('previous', 'previous.jpg', 'JPEG', 'original.jpg',
                    1000, 2000, 'aac', NULL, 3000, '已保存的字幕', 'EDITED', NULL, NULL)
            """.trimIndent())
            db.version = 1
        }
        val db = Room.databaseBuilder(app, LibraryDatabase::class.java, dbFile.absolutePath).build()
        try {
            val prior = checkNotNull(db.photos().find("previous"))
            assertEquals("previous.jpg", prior.name)
            assertEquals("已保存的字幕", prior.transcript)
            assertEquals("aac", prior.audioId)
            assertNull(prior.photoTakenAt)
            assertNull(prior.recordedAt)
        } finally {
            db.close()
        }

        val jpeg = temp.newFile("camera.jpg")
        val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        jpeg.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
        ExifInterface(jpeg).apply {
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2024:01:02 03:04:05")
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+08:00")
            saveAttributes()
        }
        val result = PhotoStore(app).import(Uri.fromFile(jpeg), temp.newFolder()) as PhotoStore.Import.Ready
        assertEquals(Instant.parse("2024-01-01T19:04:05Z").toEpochMilli(), result.draft.photoTakenAt)
        assertNull(result.draft.recordedAt)
    }

    @Test
    fun savedRecordingRemainsPlayableAndLibraryPagesKeepCaptionPreference() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val library = app.library
        val source = temp.newFile("library-sample.png")
        val bitmap = Bitmap.createBitmap(72, 56, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val draft = (PhotoStore(app).import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val audio = temp.newFile("library-sample.m4a")
        val wave = WaveReader.readWave(instrumentation.context.assets, "mandarin.wav")
        encodeAac(wave.samples, wave.sampleRate, audio)
        val first = library.add(draft)
        var second: LibraryPhoto? = null
        try {
            val recordedAt = System.currentTimeMillis()
            val saved = library.saveRecording(first.id, audio, Audio.durationMs(audio), recordedAt)
            assertEquals(recordedAt, saved.recordedAt)
            assertEquals(TranscriptStatus.PENDING, saved.transcriptStatus)
            assertNotNull(saved.pendingWork)
            assertTrue(saved.hasAudio)
            library.openAudio(first.id, requireNotNull(saved.audioId)).use {
                assertArrayEquals(audio.readBytes(), it.file.readBytes())
            }
            val archived = withTimeout(90_000) {
                library.photos.mapNotNull { photos ->
                    photos.firstOrNull { it.id == first.id && it.pendingWork == null && it.hasAudio }
                }.first()
            }
            assertEquals(TranscriptStatus.RECOGNIZED, archived.transcriptStatus)
            assertTrue(archived.transcript.contains("我的研究"))
            assertNull(archived.draftAudioName)
            assertEquals(saved.audioId, archived.audioId)
            PhotoContainer.verify(File(app.filesDir, "library/" + first.id + "/" + archived.imageName))

            val other = library.add(draft.copy(name = "library-second.png"))
            second = other
            val caption = "这是第二张照片的字幕。"
            library.editTranscript(other.id, caption)

            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                untilDisplayed(screen, "我的相册")
                untilDisplayed(screen, "library-second.png")
                screen.onActivity { it.showPhoto(other.id) }
                setCaptions(screen, false)
                untilDisplayed(screen, "1 / 2", match = { it.startsWith("1 / ") })
                screen.onActivity { assertNull(it.window.decorView.findText(caption)) }
                setCaptions(screen, true)
                untilDisplayed(screen, caption)
                screen.onActivity { activity ->
                    val next = activity.findViewById<View>(R.id.next_photo)
                    assertTrue(next.isEnabled)
                    next.performClick()
                }
                untilDisplayed(screen, "2 / 2", match = { it.startsWith("2 / ") })
                untilDisplayed(screen, archived.transcript)
                screen.onActivity { activity ->
                    val previous = activity.findViewById<View>(R.id.previous_photo)
                    assertTrue(previous.isEnabled)
                    previous.performClick()
                }
                untilDisplayed(screen, "1 / 2", match = { it.startsWith("1 / ") })
                untilDisplayed(screen, caption)
                setCaptions(screen, false)
                untilHidden(screen, caption)
            }
        } finally {
            library.delete(first.id)
            second?.let { library.delete(it.id) }
        }
    }

    private fun setCaptions(screen: ActivityScenario<MainActivity>, visible: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        do {
            var ready = false
            screen.onActivity { activity ->
                val toggle = activity.findViewById<MaterialButton>(R.id.caption_toggle)
                ready = toggle?.isEnabled == true
                if (ready && toggle.isChecked != visible) toggle.performClick()
            }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Caption toggle was unavailable")
    }

    @Test
    fun multiplePickedPhotosOpenFirstAndKeepSelectionOrder() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val prefix = "picker-" + System.nanoTime()
        val workspace = File(app.cacheDir, "shared/" + prefix).apply { mkdirs() }
        val first = File(workspace, prefix + "-first.png")
        val broken = File(workspace, prefix + "-broken.png").apply { writeText("invalid picture") }
        val second = File(workspace, prefix + "-second.png")
        val bitmap = Bitmap.createBitmap(72, 56, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        for (file in listOf(first, second)) {
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        bitmap.recycle()
        fun uri(file: File) = FileProvider.getUriForFile(app, app.packageName + ".files", file)
        val result = Intent().apply {
            clipData = ClipData.newRawUri("Picked photos", uri(first)).apply {
                addItem(ClipData.Item(uri(broken)))
                addItem(ClipData.Item(uri(second)))
            }
        }
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.type != "image/*") return null
                if (intent.action == Intent.ACTION_OPEN_DOCUMENT) {
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
                }
                return Instrumentation.ActivityResult(Activity.RESULT_OK, result)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                screen.onActivity { it.selectPhotos() }
                untilDisplayed(screen, "1 / 2", match = { it.startsWith("1 / ") })
                photoViewport(screen, first.name)
                screen.onActivity { it.findViewById<View>(R.id.next_photo).performClick() }
                untilDisplayed(screen, "2 / 2", match = { it.startsWith("2 / ") })
                photoViewport(screen, second.name)
            }
            val imported = app.library.photos.first().filter { it.name.startsWith(prefix) }
            assertEquals(setOf(first.name, second.name), imported.map { it.name }.toSet())
        } finally {
            instrumentation.removeMonitor(monitor)
            app.library.photos.first().filter { it.name.startsWith(prefix) }.forEach { app.library.delete(it.id) }
            workspace.deleteRecursively()
        }
    }

    @Test
    fun photoPinchAndPanLeavePagingAvailableAtFitSize() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val source = temp.newFile("gesture-sample.png")
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val store = PhotoStore(app)
        val draft = (store.import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val first = app.library.add(draft)
        var second: LibraryPhoto? = null
        try {
            val other = app.library.add(draft.copy(name = "gesture-second.png"))
            second = other
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                screen.onActivity { it.showPhoto(first.id, listOf(first.id, other.id)) }
                val fitted = photoViewport(screen, first.name)
                screen.onActivity { activity ->
                    val captionToggle = activity.findViewById<View>(R.id.caption_toggle)
                    assertFalse("A photo without text should not enable captions", captionToggle.isEnabled)
                    val toggleLocation = IntArray(2).also(captionToggle::getLocationOnScreen)
                    if (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                        assertTrue("Controls should be left of the photograph", toggleLocation[0] + captionToggle.width <= fitted.area.left)
                    } else {
                        assertTrue("Toolbar should be above the photograph", toggleLocation[1] + captionToggle.height <= fitted.area.top)
                    }
                }
                pinch(fitted.area, from = 0.09f, to = 0.4f)
                val zoomed = photoViewport(screen, first.name)
                assertTrue("Pinch should enlarge the photo", zoomed.scale > fitted.scale * 1.3f)
                drag(fitted.area, from = 0f, to = 0.24f)
                val panned = photoViewport(screen, first.name)
                assertTrue("A horizontal drag should move the enlarged photo", panned.left > zoomed.left + 5f)
                assertEquals(zoomed.scale, panned.scale, 0.01f)

                pinch(fitted.area, from = 0.4f, to = 0.04f)
                val reduced = photoViewport(screen, first.name)
                assertEquals(fitted.scale, reduced.scale, 0.01f)
                assertEquals(fitted.left, reduced.left, 0.1f)
                drag(fitted.area, from = 0.28f, to = -0.32f)
                assertEquals(fitted.scale, photoViewport(screen, other.name).scale, 0.01f)
            }
        } finally {
            app.library.delete(first.id)
            second?.let { app.library.delete(it.id) }
        }
    }

    @Test
    fun albumMenuPersistsRecordingPreferenceAndClearsOnlyAvailableCache() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val active = app.cache.workspace("recording-")
        val recording = File(active, "in-progress.m4a").apply { writeBytes(byteArrayOf(3, 1, 4)) }
        val share = app.cache.shareWorkspace()
        val readyShare = File(share, "share.jpg").apply { writeBytes(ByteArray(4096)) }
        app.cache.release(share)
        val source = temp.newFile("cache-test.png")
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val originalBytes = source.readBytes()
        val draft = (PhotoStore(app).import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val saved = app.library.add(draft.copy(transcript = "已保存的字幕", transcriptStatus = TranscriptStatus.EDITED))
        val storedImage = File(app.filesDir, "library/" + saved.id + "/" + saved.imageName)
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                openAlbumMenuItem(screen, "关于", R.id.aboutFragment)
                untilDisplayed(screen, "版本", match = { it.startsWith("版本 ") })
                untilDisplayed(screen, "离线转写模型")
                screen.onActivity { activity ->
                    val body = activity.findViewById<TextView>(R.id.about_version).parent as View
                    (body.parent as ScrollView).scrollTo(0, body.height)
                    assertTrue(activity.window.decorView.findText("查看模型来源与许可证")?.performClick() == true)
                }
                clickDialogButton("模型来源与许可证", "Version 2.0, January 2004", "关闭")
                screen.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                untilDisplayed(screen, "我的相册")
                openAlbumMenuItem(screen, "设置", R.id.settingsFragment)
                screen.onActivity { activity ->
                    val confirmation = activity.findViewById<MaterialSwitch>(R.id.confirm_overwrite)
                    assertTrue(confirmation.isChecked)
                    confirmation.performClick()
                    val speed = activity.findViewById<MaterialButton>(R.id.playback_seek_speed)
                    assertTrue(speed.text.toString().endsWith("2x"))
                    assertTrue(speed.performClick())
                }
                clickDialogButton("快进／快退速度", "1.5x", "3x")
                screen.recreate()
                untilDisplayed(screen, "重录前确认覆盖")
                untilDisplayed(screen, "快进／快退速度 · 3x")
                untilDisplayed(screen, "可清理缓存（大写单位）", match = {
                    it.startsWith("可清理缓存 · ") && it.substringAfter(" · ").none(Char::isLowerCase)
                })
                screen.onActivity { activity ->
                    val confirmation = activity.findViewById<MaterialSwitch>(R.id.confirm_overwrite)
                    assertFalse(confirmation.isChecked)
                    confirmation.performClick()
                    assertTrue(activity.findViewById<View>(R.id.playback_seek_speed).performClick())
                }
                clickDialogButton("快进／快退速度", "4x", "2x")
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.clear_cache).performClick())
                }
                untilDisplayed(screen, "已清理（大写单位）", match = {
                    it.startsWith("已清理 ") && it.substringAfter("已清理 ").none(Char::isLowerCase)
                })
            }
            assertFalse("Completed share should be removed", readyShare.exists())
            assertArrayEquals(byteArrayOf(3, 1, 4), recording.readBytes())
            assertArrayEquals(originalBytes, storedImage.readBytes())
            assertEquals("已保存的字幕", app.library.photos.first().first { it.id == saved.id }.transcript)
        } finally {
            app.cache.discard(active)
            app.cache.discard(share)
            app.library.delete(saved.id)
        }
    }

    private fun openAlbumMenuItem(screen: ActivityScenario<MainActivity>, title: String, itemId: Int) {
        untilDisplayed(screen, "我的相册")
        screen.onActivity { activity -> activity.findViewById<View>(R.id.album_menu).performClick() }
        untilDisplayed(screen, title)
        screen.onActivity { activity -> assertTrue(activity.findViewById<View>(itemId).performClick()) }
    }

    @Test
    fun aboutVersionChecksThenOpensTheSpecificRelease() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val requestedRelease = CompletableDeferred<String?>()
        val openedPages = Channel<Uri>(Channel.UNLIMITED)
        var requests = 0
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                requireNotNull(modelClass.cast(ReleaseUpdateViewModel {
                    requests++
                    if (requests == 1) null else requestedRelease.await()
                }))
        }
        val browser = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                openedPages.trySend(requireNotNull(intent.data))
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        instrumentation.addMonitor(browser)
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                screen.onActivity { ViewModelProvider(it, factory)[ReleaseUpdateViewModel::class.java] }
                openAlbumMenuItem(screen, "关于", R.id.aboutFragment)
                screen.onActivity { activity ->
                    val body = activity.findViewById<TextView>(R.id.about_version).parent as View
                    (body.parent as ScrollView).scrollTo(0, body.height)
                }
                untilDisplayed(screen, "GitHub 项目主页")
                screen.onActivity { activity ->
                    assertTrue(activity.window.decorView.findText("GitHub 项目主页")?.performClick() == true)
                }
                assertEquals("https://github.com/savet-save/photo_phonograph",
                    withTimeout(5_000) { openedPages.receive() }.toString())
                screen.onActivity { activity ->
                    val version = activity.findViewById<TextView>(R.id.about_version)
                    ((version.parent as View).parent as ScrollView).scrollTo(0, 0)
                    assertNull(version.compoundDrawablesRelative[2])
                    assertTrue(version.performClick())
                }
                untilDisplayed(screen, "暂无公开的正式发布")
                screen.onActivity { activity ->
                    val version = activity.findViewById<TextView>(R.id.about_version)
                    assertNull(version.compoundDrawablesRelative[2])
                    assertTrue(version.performClick())
                    assertEquals(2, requests)
                }
                untilDisplayed(screen, "检查中…", match = { it.endsWith("检查中…") })
                requestedRelease.complete("v99.0.0")
                untilDisplayed(screen, "发现新版本 v99.0.0")
                screen.recreate()
                untilDisplayed(screen, "版本", match = { it.startsWith("版本 ") })
                screen.onActivity { activity ->
                    val version = activity.findViewById<TextView>(R.id.about_version)
                    assertNotNull(version.compoundDrawablesRelative[2])
                    assertEquals("可更新至 v99.0.0", ViewCompat.getStateDescription(version))
                    assertTrue(version.performClick())
                    assertEquals(2, requests)
                }
                assertEquals("https://github.com/savet-save/photo_phonograph/releases/tag/v99.0.0",
                    withTimeout(5_000) { openedPages.receive() }.toString())
            }
        } finally {
            instrumentation.removeMonitor(browser)
            openedPages.close()
        }
    }

    private fun clickDialogButton(title: String, bodyText: String, button: String) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        val automation = instrumentation.uiAutomation
        do {
            val root = automation.rootInActiveWindow
            if (root?.findAccessibilityNodeInfosByText(title)?.isNotEmpty() == true) {
                assertTrue("Dialog <$title> did not show <$bodyText>",
                    root.findAccessibilityNodeInfosByText(bodyText).isNotEmpty())
                val action = root.findAccessibilityNodeInfosByText(button).firstOrNull { it.isClickable }
                assertTrue("Dialog <$title> did not offer <$button>",
                    action?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
                instrumentation.waitForIdleSync()
                return
            }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Dialog <$title> did not appear")
    }

    private data class PhotoViewport(val area: Rect, val scale: Float, val left: Float)

    private fun photoViewport(screen: ActivityScenario<MainActivity>, name: String): PhotoViewport {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            var result: PhotoViewport? = null
            screen.onActivity { activity ->
                val photo = activity.window.decorView.findPhoto(name)
                if (photo != null) {
                    val origin = IntArray(2).also(photo::getLocationOnScreen)
                    val matrix = FloatArray(9).also(photo.imageMatrix::getValues)
                    result = PhotoViewport(
                        Rect(origin[0], origin[1], origin[0] + photo.width, origin[1] + photo.height),
                        matrix[Matrix.MSCALE_X], matrix[Matrix.MTRANS_X],
                    )
                }
            }
            result?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Photo viewport did not show <$name>")
    }

    private fun View.findPhoto(name: String): ZoomPhotoView? {
        if (this is ZoomPhotoView && contentDescription == name && drawable != null && getGlobalVisibleRect(Rect())) {
            return this
        }
        if (this is ViewGroup) {
            for (index in 0 until childCount) getChildAt(index).findPhoto(name)?.let { return it }
        }
        return null
    }

    private fun pinch(area: Rect, from: Float, to: Float) {
        val down = SystemClock.uptimeMillis()
        val center = area.exactCenterX()
        val y = area.exactCenterY()
        val start = area.width() * from
        sendTouch(down, MotionEvent.ACTION_DOWN, y, center - start)
        sendTouch(down, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            y, center - start, center + start)
        for (step in 1..12) {
            val halfSpan = area.width() * (from + (to - from) * step / 12)
            SystemClock.sleep(16)
            sendTouch(down, MotionEvent.ACTION_MOVE, y, center - halfSpan, center + halfSpan)
        }
        val end = area.width() * to
        sendTouch(down, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            y, center - end, center + end)
        sendTouch(down, MotionEvent.ACTION_UP, y, center - end)
    }

    private fun drag(area: Rect, from: Float, to: Float) {
        val down = SystemClock.uptimeMillis()
        val center = area.exactCenterX()
        val y = area.exactCenterY()
        sendTouch(down, MotionEvent.ACTION_DOWN, y, center + area.width() * from)
        for (step in 1..10) {
            SystemClock.sleep(16)
            sendTouch(down, MotionEvent.ACTION_MOVE, y, center + area.width() * (from + (to - from) * step / 10))
        }
        sendTouch(down, MotionEvent.ACTION_UP, y, center + area.width() * to)
    }

    private fun sendTouch(down: Long, action: Int, y: Float, vararg x: Float) {
        val pointers = Array(x.size) { index -> MotionEvent.PointerProperties().apply {
            id = index
            toolType = MotionEvent.TOOL_TYPE_FINGER
        } }
        val coordinates = Array(x.size) { index -> MotionEvent.PointerCoords().apply {
            this.x = x[index]
            this.y = y
            pressure = 1f
            size = 1f
        } }
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x.size, pointers, coordinates,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try {
            instrumentation.sendPointerSync(event)
        } finally {
            event.recycle()
        }
    }

    private fun untilHidden(screen: ActivityScenario<MainActivity>, text: String) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            var found = false
            screen.onActivity { found = it.window.decorView.findText(text) != null }
            if (!found) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Caption was still visible")
    }

    private fun untilDisplayed(screen: ActivityScenario<MainActivity>, text: String, match: (String) -> Boolean = { it == text }) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            var found = false
            screen.onActivity { activity -> found = activity.window.decorView.findText(match) != null }
            if (found) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Editor did not show <$text>")
    }

    private fun View.findText(value: String) = findText { it == value }

    private fun View.findText(match: (String) -> Boolean): TextView? {
        if (this is TextView && isShown && match(text.toString()) && getGlobalVisibleRect(Rect())) return this
        if (this is ViewGroup) {
            for (index in 0 until childCount) getChildAt(index).findText(match)?.let { return it }
        }
        return null
    }

    private fun decode(file: File): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, _, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    private fun encodeAac(samples: FloatArray, sampleRate: Int, file: File) {
        val mime = MediaFormat.MIMETYPE_AUDIO_AAC
        val format = MediaFormat.createAudioFormat(mime, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 48_000)
        }
        val encoder = MediaCodec.createEncoderByType(mime)
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            var consumed = 0
            var ended = false
            val info = MediaCodec.BufferInfo()
            val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                if (!ended) {
                    val index = encoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val input = checkNotNull(encoder.getInputBuffer(index)).order(ByteOrder.nativeOrder())
                        val count = minOf(input.remaining() / 2, 1024, samples.size - consumed)
                        for (i in 0 until count) input.putShort((samples[consumed + i].coerceIn(-1f, 1f) * 32767).toInt().toShort())
                        val flags = if (count == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        encoder.queueInputBuffer(index, 0, count * 2, consumed * 1_000_000L / sampleRate, flags)
                        consumed += count
                        ended = count == 0
                    }
                }
                val index = encoder.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                } else if (index >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        muxer.writeSampleData(track, checkNotNull(encoder.getOutputBuffer(index)), info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
            error("AAC test fixture encoder timed out")
        } finally {
            try {
                if (track >= 0) muxer.stop()
            } finally {
                muxer.release()
                encoder.release()
            }
        }
    }
}
