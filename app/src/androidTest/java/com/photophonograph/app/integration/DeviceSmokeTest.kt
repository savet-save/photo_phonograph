package com.photophonograph.app.integration

import android.accessibilityservice.AccessibilityServiceInfo

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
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
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.graphics.Insets
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.NavHostFragment
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import com.k2fsa.sherpa.onnx.WaveReader
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.audio.Audio
import com.photophonograph.app.audio.CaptionNumberStyle
import com.photophonograph.app.audio.MandarinRecognizer
import com.photophonograph.app.data.library.AudioTrack
import com.photophonograph.app.data.library.CaptionBounds
import com.photophonograph.app.data.library.LibraryDatabase
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.OnboardingPhoto
import com.photophonograph.app.data.library.PhotoCaption
import com.photophonograph.app.data.library.PhotoLibrary
import com.photophonograph.app.data.library.PhotoStore
import com.photophonograph.app.data.library.TranscriptStatus
import com.photophonograph.app.data.library.TrackRecording
import com.photophonograph.app.data.photo.PhotoContainer
import com.photophonograph.app.data.photo.PhotoFormat
import com.photophonograph.app.data.photo.StaticPhoto
import com.photophonograph.app.ui.CameraMode
import com.photophonograph.app.ui.EditorViewModel
import com.photophonograph.app.ui.MainActivity
import com.photophonograph.app.ui.album.LibraryFragment
import com.photophonograph.app.ui.camera.CameraActivity
import com.photophonograph.app.ui.camera.CameraZoomBar
import com.photophonograph.app.ui.camera.setCameraPreviewGestures
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.viewerColor
import com.photophonograph.app.ui.info.AboutFragment
import com.photophonograph.app.ui.info.ReleaseUpdateViewModel
import com.photophonograph.app.ui.info.SettingsFragment
import com.photophonograph.app.ui.viewer.FloatingPlayback
import com.photophonograph.app.ui.viewer.PhotoViewerFragment
import com.photophonograph.app.ui.viewer.ViewerView
import com.photophonograph.app.ui.viewer.ZoomPhotoView
import com.photophonograph.app.utils.audioTime
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.file.Files
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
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
    fun cameraZoomBarDistinguishesAnActualLensFromTheSystemCameraShortcut() {
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.AppTheme)
            var requestedRatio: Float? = null
            var systemRequests = 0
            val bar = CameraZoomBar(context).apply {
                onZoom = { requestedRatio = it }
                onSystemWide = { systemRequests++ }
            }
            val presets = listOf(0.6f, 1f, 2f)
            bar.render(presets, 1f, offerSystemWide = false)
            val wide = bar.getChildAt(0) as TextView
            val normal = bar.getChildAt(1) as TextView
            val format = java.text.NumberFormat.getNumberInstance(context.resources.configuration.locales[0])
            val label = format.format(0.6)
            assertEquals(label, wide.text.toString())
            assertEquals(context.getString(R.string.camera_zoom_ratio, format.format(1)), normal.text.toString())
            assertTrue(normal.isSelected)
            assertTrue(wide.performClick())
            assertEquals(0.6f, requestedRatio)
            bar.render(presets, 0.6f, offerSystemWide = false)
            assertTrue(wide.isSelected)
            assertFalse(normal.isSelected)
            assertEquals(context.getString(R.string.camera_zoom_ratio, label), wide.text.toString())
            assertEquals(format.format(1), normal.text.toString())
            assertEquals(0, systemRequests)

            bar.render(listOf(1f, 2f), 1f, offerSystemWide = true)
            val system = bar.getChildAt(0) as TextView
            assertEquals(context.getString(R.string.camera_system_wide), system.text.toString())
            assertTrue(system.performClick())
            assertEquals(1, systemRequests)
            assertEquals(0.6f, requestedRatio)
        }
    }

    @Test
    fun cameraPinchZoomsBothWaysAndKeepsSingleTapFocus() {
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val preview = View(context)
            val focusPoints = mutableListOf<Pair<Float, Float>>()
            val scaleFactors = mutableListOf<Float>()
            preview.setCameraPreviewGestures(
                focus = { x, y -> focusPoints += x to y },
                zoom = { factor -> scaleFactors += factor },
            )
            val center = context.dp(220).toFloat()
            val y = context.dp(160).toFloat()

            fun touch(down: Long, action: Int, vararg x: Float) = sendTouch(down, action, y, *x) {
                assertTrue(preview.dispatchTouchEvent(it))
            }
            fun tap(at: Float) {
                val down = SystemClock.uptimeMillis()
                touch(down, MotionEvent.ACTION_DOWN, at)
                touch(down, MotionEvent.ACTION_UP, at)
            }

            tap(center)
            val down = SystemClock.uptimeMillis()
            val initialSpan = context.dp(45)
            touch(down, MotionEvent.ACTION_DOWN, center - initialSpan)
            touch(down, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                center - initialSpan, center + initialSpan)
            for (halfSpanDp in listOf(120, 180, 125)) {
                val halfSpan = context.dp(halfSpanDp)
                touch(down, MotionEvent.ACTION_MOVE, center - halfSpan, center + halfSpan)
            }
            val finalSpan = context.dp(125)
            touch(down, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                center - finalSpan, center + finalSpan)
            touch(down, MotionEvent.ACTION_UP, center - finalSpan)
            tap(center + initialSpan)

            assertTrue(scaleFactors.any { it > 1f })
            assertTrue(scaleFactors.any { it < 1f })
            assertEquals(listOf(center to y, center + initialSpan to y), focusPoints)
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
        val payload = PhotoContainer.Payload(
            mapOf(1 to audio), transcript, """{"durationMs":13000,"transcriptStatus":"edited"}""".toByteArray(),
        )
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
            assertArrayEquals(audio.readBytes(), checkNotNull(reopened.payload).audio.getValue(1).readBytes())
            assertArrayEquals(transcript, reopened.payload.transcript)

            RandomAccessFile(archived, "rw").use {
                it.seek(it.length() - 20)
                it.writeInt(3)
            }
            val imported = store.import(Uri.fromFile(archived), temp.newFolder()) as PhotoStore.Import.Ready
            assertArrayEquals(original.readBytes(), imported.draft.image.readBytes())
            assertTrue("$format future version changed the preview", decode(original).sameAs(imported.draft.preview))
            assertTrue(imported.draft.recordings.isEmpty())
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
        val track = AudioTrack("sample", 1, duration, recordedAt, TranscriptStatus.RECOGNIZED, PhotoCaption(text))
        val draft = original.copy(recordings = listOf(TrackRecording(track, audio)), photoTakenAt = takenAt)
        store.stage(draft.image, draft.recordings, export, draft.photoTakenAt)
        val reopened = (store.import(Uri.fromFile(export), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val reopenedRecording = reopened.recordings.single()
        assertEquals(text, reopenedRecording.track.caption.text)
        assertEquals(duration, reopenedRecording.track.durationMs)
        assertEquals(TranscriptStatus.RECOGNIZED, reopenedRecording.track.status)
        assertEquals(takenAt, reopened.photoTakenAt)
        assertEquals(recordedAt, reopenedRecording.track.recordedAt)
        assertArrayEquals(audio.readBytes(), reopenedRecording.audio.readBytes())
        assertArrayEquals(source.readBytes(), reopened.image.readBytes())

        val shared = Files.createTempDirectory(File(app.cacheDir, "shared").apply { mkdirs() }.toPath(), "test-").toFile()
        val gallery = Build.VERSION.SDK_INT >= 29
        val uri = if (gallery) {
            store.saveToGallery(export, draft)
        } else {
            val file = export.copyTo(File(shared, draft.exportName(app)))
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
                val playLabel = audioTime(duration)
                val buttonBounds = Rect()
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    val pager = activity.findViewById<View>(R.id.photo_pager)
                    val viewer = (play.parent as View).parent as View
                    val viewerBounds = Rect().also { assertTrue(viewer.getGlobalVisibleRect(it)) }
                    val pagerBounds = Rect().also { assertTrue(pager.getGlobalVisibleRect(it)) }
                    assertTrue(play.isEnabled)
                    assertEquals(playLabel, play.text.toString())
                    assertFalse((play.parent as FloatingPlayback).timeline.isShown)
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
                sendTouch(down, MotionEvent.ACTION_UP, y, x + buttonBounds.width())
                untilDisplayed(screen, playLabel)

                val forward = SystemClock.uptimeMillis()
                sendTouch(forward, MotionEvent.ACTION_DOWN, y, x)
                SystemClock.sleep(1_150)
                sendTouch(forward, MotionEvent.ACTION_UP, y, x)
                SystemClock.sleep(350)
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    assertFalse((play.parent as FloatingPlayback).timeline.isShown)
                    assertNotEquals(Color.WHITE, play.currentTextColor)
                    assertTrue(play.performClick())
                }
                untilPlaybackStarts(screen)
                SystemClock.sleep(300)
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    val timeline = (play.parent as FloatingPlayback).timeline
                    assertTrue(timeline.isShown)
                    assertTrue((play.parent as View).width > buttonBounds.width())
                }
                val trackBounds = Rect()
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    assertTrue((play.parent as FloatingPlayback).timeline.getGlobalVisibleRect(trackBounds))
                }
                val tap = SystemClock.uptimeMillis()
                sendTouch(tap, MotionEvent.ACTION_DOWN, trackBounds.exactCenterY(), trackBounds.exactCenterX())
                sendTouch(tap, MotionEvent.ACTION_UP, trackBounds.exactCenterY(), trackBounds.exactCenterX())
                untilPlaybackStarts(screen)
                screen.recreate()
                untilPlaybackStarts(screen)
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    assertTrue((play.parent as FloatingPlayback).timeline.progress >= 400)
                    assertTrue(play.performClick())
                    val control = play.parent as FloatingPlayback
                    assertTrue(control.timeline.isShown)
                    assertTrue(control.pausedTime.isShown)
                    assertNotEquals(Color.WHITE, control.pausedTime.currentTextColor)
                    assertEquals(control.bottom, activity.findViewById<View>(R.id.record_photo).bottom)
                }
                screen.recreate()
                untilDisplayed(screen, "已恢复暂停进度", match = { it == audioTime(duration / 2) ||
                    it == audioTime(duration / 2 + 1000) || it == audioTime(duration / 2 + 2000) })
                screen.onActivity { activity ->
                    val play = activity.findViewById<MaterialButton>(R.id.photo_playback)
                    val control = play.parent as FloatingPlayback
                    assertTrue(control.pausedTime.isShown)
                    assertTrue(control.timeline.isShown)
                    assertTrue(control.timeline.progress >= 400)
                    assertTrue(control.timeline.getGlobalVisibleRect(trackBounds))
                }
                val pausedTap = SystemClock.uptimeMillis()
                val quarter = trackBounds.left + trackBounds.width() / 4f
                sendTouch(pausedTap, MotionEvent.ACTION_DOWN, trackBounds.exactCenterY(), quarter)
                sendTouch(pausedTap, MotionEvent.ACTION_UP, trackBounds.exactCenterY(), quarter)
                untilPlaybackStarts(screen)
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.record_photo).performClick())
                }
                clickDialogButton("再次录音", "新建音轨", "覆盖音轨", click = false)
                clickDialogButton("再次录音", "新建音轨", "取消")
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

                viewer.play.render(true, true, "00:01", true, 0.2f)
                viewer.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                )
                viewer.layout(0, 0, width, height)
                val bar = bounds(viewer.play)
                assertTrue(bar.width() > play.width())
                assertTrue(photo.contains(bar))
                assertTrue(bar.right < record.left)
                if (portrait) assertEquals((record.left - bar.right).toFloat(), bar.left.toFloat(), 2f)
                else assertEquals(width / 2f - context.dp(32), bar.exactCenterX(), 2f)
            }
        }
    }

    @Test
    fun photoDetailsUseImmersiveModeAndRestoreAlbumBars() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val source = temp.newFile("fullscreen.png")
        Bitmap.createBitmap(96, 72, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
            source.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        val store = PhotoStore(app)
        val draft = (store.import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val photo = app.library.add(draft)
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                untilDisplayed(screen, "fullscreen.png")
                var orientation = Configuration.ORIENTATION_UNDEFINED
                screen.onActivity { orientation = it.resources.configuration.orientation }
                untilSystemBars(screen, orientation, fullscreen = false)
                screen.onActivity { activity ->
                    val title = checkNotNull(activity.window.decorView.findText("fullscreen.png"))
                    assertTrue(((title.parent as View).parent as View).performClick())
                }
                untilSystemBars(screen, orientation, fullscreen = true)
                screen.recreate()
                untilSystemBars(screen, orientation, fullscreen = true)

                val portrait = orientation == Configuration.ORIENTATION_PORTRAIT
                val otherFeature = if (portrait) PackageManager.FEATURE_SCREEN_LANDSCAPE
                    else PackageManager.FEATURE_SCREEN_PORTRAIT
                if (app.packageManager.hasSystemFeature(otherFeature)) {
                    val requested = if (portrait) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    orientation = if (portrait) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                    screen.onActivity { it.requestedOrientation = requested }
                    untilSystemBars(screen, orientation, fullscreen = true)
                }

                screen.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                untilSystemBars(screen, orientation, fullscreen = false)
            }
        } finally {
            app.library.delete(photo.id)
        }
    }

    @Suppress("DEPRECATION")
    private fun untilSystemBars(screen: ActivityScenario<MainActivity>, orientation: Int, fullscreen: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        var lastState = "no window insets"
        val barTypes = listOf(WindowInsetsCompat.Type.statusBars(), WindowInsetsCompat.Type.navigationBars())
        val behavior = if (fullscreen) WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            else WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        do {
            var ready = false
            screen.onActivity { activity ->
                val root = activity.findViewById<View>(R.id.main_root)
                val insets = ViewCompat.getRootWindowInsets(root) ?: return@onActivity
                val pager = root.findViewById<View>(R.id.photo_pager)
                val insetTypes = WindowInsetsCompat.Type.displayCutout() or
                    (if (fullscreen) 0 else WindowInsetsCompat.Type.systemBars())
                val padding = Insets.of(root.paddingLeft, root.paddingTop, root.paddingRight, root.paddingBottom)
                val controller = WindowCompat.getInsetsController(activity.window, root)
                val barsMatch = if (Build.VERSION.SDK_INT >= 30) {
                    barTypes.all { type ->
                        insets.getInsetsIgnoringVisibility(type) == Insets.NONE || insets.isVisible(type) != fullscreen
                    }
                } else {
                    val legacyBars = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    val flags = activity.window.decorView.systemUiVisibility and legacyBars
                    flags == if (fullscreen) legacyBars else 0
                }
                val rootBounds = Rect()
                val photoBounds = Rect()
                val fillsWindow = (pager?.getGlobalVisibleRect(photoBounds) == true && root.getGlobalVisibleRect(rootBounds) &&
                    photoBounds.bottom == rootBounds.bottom - padding.bottom)
                val safeInsets = insets.getInsetsIgnoringVisibility(insetTypes)
                val behaviorMatches = when {
                    !fullscreen -> true
                    Build.VERSION.SDK_INT >= 30 -> controller.systemBarsBehavior == behavior
                    else -> activity.window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY != 0
                }
                lastState = "orientation=${activity.resources.configuration.orientation}, barsMatch=$barsMatch, " +
                    "behavior=${controller.systemBarsBehavior}, padding=$padding, safeInsets=$safeInsets, pager=${pager != null}"
                ready = activity.resources.configuration.orientation == orientation && behaviorMatches &&
                    barsMatch && padding == safeInsets &&
                    (if (fullscreen) fillsWindow else pager == null)
            }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Unexpected system bars (fullscreen=$fullscreen, orientation=$orientation): $lastState")
    }

    @Test
    fun onboardingPhotoShowsItsCaptionsAndPlaysTheBundledNarration() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val library = app.library
        val sample = withTimeout(10_000) {
            library.photos.mapNotNull { photos -> photos.firstOrNull { it.id == OnboardingPhoto.ID } }.first()
        }
        library.installOnboardingPhoto()
        val sampleName = app.getString(R.string.onboarding_filename)
        val sampleCaptions = OnboardingPhoto.captions(app)
        assertEquals(1, library.photos.first().count { it.id == sample.id })
        assertEquals(sampleName, sample.name)
        assertEquals(sampleCaptions, sample.tracks.map { it.caption })
        assertEquals(listOf(1, 2), sample.tracks.map { it.number })
        sample.tracks.forEach { track ->
            assertTrue(track.durationMs > 0)
            val bundled = app.assets.open(OnboardingPhoto.audioAsset(track.number)).use { it.readBytes() }
            library.openAudio(sample.id, track.id).use { assertArrayEquals(bundled, it.file.readBytes()) }
        }

        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
            untilDisplayed(screen, sampleName)
            screen.onActivity { activity ->
                val title = checkNotNull(activity.window.decorView.findText(sampleName))
                assertTrue((title.parent.parent as View).performClick())
            }
            photoViewport(screen, sampleName)
            val (first, second) = sampleCaptions
            untilDisplayed(screen, first.text)
            untilDisplayed(screen, second.text)

            assertEquals(captionArea(screen, first.text), enterCaptionEdit(screen, first.text))
            fun checkHistory(canUndo: Boolean, canRedo: Boolean) {
                screen.onActivity { activity ->
                    for ((label, enabled) in listOf(R.string.undo_caption to canUndo, R.string.redo_caption to canRedo)) {
                        val button = activity.captionControl(label)
                        assertEquals("${button.contentDescription} enabled", enabled, button.isEnabled)
                        assertEquals("${button.contentDescription} opacity", enabled, button.alpha == 1f)
                    }
                }
            }
            checkHistory(false, false)
            val secondArea = captionArea(screen, second.text)
            tapCaption(secondArea)
            val handle = captionControlArea(screen, R.string.rotate_caption)
            assertTrue(abs(handle.centerY() - secondArea.bottom) < handle.height())
            moveCaptionTouch(handle.exactCenterX(), handle.exactCenterY(), -handle.width().toFloat(), handle.height().toFloat())
            checkHistory(true, false)
            screen.onActivity {
                val box = it.window.decorView.findText(second.text)?.parent as View
                assertTrue(abs(box.rotation) > 1f)
            }
            tapCaption(captionControlArea(screen, R.string.undo_caption))
            checkHistory(false, true)
            tapCaption(captionArea(screen, first.text))
            tapCaption(captionControlArea(screen, R.string.delete_caption))
            untilHidden(screen, first.text)
            checkHistory(true, false)
            tapCaption(captionControlArea(screen, R.string.undo_caption))
            untilDisplayed(screen, first.text)
            tapCaption(captionControlArea(screen, R.string.redo_caption))
            untilHidden(screen, first.text)
            screen.onActivity { assertTrue(it.window.decorView.findText("取消")?.performClick() == true) }
            untilDisplayed(screen, first.text)
            screen.onActivity { assertTrue(it.findViewById<View>(R.id.caption_toggle).performLongClick()) }
            checkCaptionChoice("1. ${first.title}", checked = true)
            checkCaptionChoice("2. ${second.title}", checked = true, toggle = true)
            untilHidden(screen, second.text)
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            untilDisplayed(screen, second.text)

            screen.onActivity { assertTrue(it.findViewById<View>(R.id.photo_playback).performClick()) }
            clickDialogButton("选择播放音轨", "1. ${first.title}", "2. ${second.title}")
            untilPlaybackStarts(screen)
            fun checkSelection(firstSelected: Boolean, secondSelected: Boolean) {
                screen.onActivity {
                    val root = it.window.decorView
                    assertEquals("First caption selection", firstSelected, (root.findText(first.text)?.parent as View).isSelected)
                    assertEquals("Second caption selection", secondSelected, (root.findText(second.text)?.parent as View).isSelected)
                }
            }
            fun finishPlayback(track: Int) {
                // Seek close to the end, then let the player finish naturally.
                SystemClock.sleep(300)
                val timeline = Rect()
                screen.onActivity {
                    val play = it.findViewById<View>(R.id.photo_playback)
                    assertTrue((play.parent as FloatingPlayback).timeline.getGlobalVisibleRect(timeline))
                }
                val down = SystemClock.uptimeMillis()
                val nearEnd = timeline.left + timeline.width() * 0.91f
                sendTouch(down, MotionEvent.ACTION_DOWN, timeline.exactCenterY(), nearEnd)
                sendTouch(down, MotionEvent.ACTION_UP, timeline.exactCenterY(), nearEnd)
                untilDisplayed(screen, audioTime(sample.tracks[track].durationMs))
                screen.onActivity { assertTrue("Playback ended without opening a dialog", it.hasWindowFocus()) }
            }
            fun play() = screen.onActivity { assertTrue(it.findViewById<View>(R.id.photo_playback).performClick()) }

            finishPlayback(1)
            checkSelection(false, false)
            play()
            clickDialogButton("选择播放音轨", "1. ${first.title}", "2. ${second.title}")
            untilPlaybackStarts(screen)
            untilPhotoFocused(screen)
            tapCaption(captionArea(screen, first.text))
            checkSelection(true, false)
            screen.onActivity {
                val button = it.findViewById<MaterialButton>(R.id.photo_playback)
                assertEquals(audioTime(sample.tracks.first().durationMs), button.text.toString())
            }
            play()
            untilPlaybackStarts(screen)
            finishPlayback(0)
            checkSelection(true, false)
            play()
            untilPlaybackStarts(screen)
            finishPlayback(0)
            checkSelection(true, false)

            val area = captionArea(screen, first.text)
            repeat(2) {
                val down = SystemClock.uptimeMillis()
                sendTouch(down, MotionEvent.ACTION_DOWN, area.exactCenterY(), area.exactCenterX())
                sendTouch(down, MotionEvent.ACTION_UP, area.exactCenterY(), area.exactCenterX())
                SystemClock.sleep(55)
            }
            checkSelection(false, false)
            play()
            clickDialogButton("选择播放音轨", "2. ${second.title}", "1. ${first.title}", click = false)
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            untilDisplayed(screen, second.text)
            // The caption is visible behind the bottom sheet even before it releases input focus.
            untilPhotoFocused(screen)
            tapCaption(captionArea(screen, second.text))
            checkSelection(false, true)
            play()
            untilPlaybackStarts(screen)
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
            val track = prior.tracks.single()
            assertEquals("已保存的字幕", track.caption.text)
            assertEquals("aac", track.id)
            assertEquals(1, track.number)
            assertNull(prior.photoTakenAt)
            assertNull(track.recordedAt)
            assertNull(prior.imageFingerprint)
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
        assertTrue(result.draft.recordings.isEmpty())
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
            val track = saved.tracks.single()
            assertEquals(recordedAt, track.recordedAt)
            assertEquals(TranscriptStatus.PENDING, track.status)
            assertNotNull(saved.pendingWork)
            assertTrue(saved.hasAudio)
            library.openAudio(first.id, track.id).use {
                assertArrayEquals(audio.readBytes(), it.file.readBytes())
            }
            val archived = withTimeout(90_000) {
                library.photos.mapNotNull { photos ->
                    photos.firstOrNull { it.id == first.id && it.pendingWork == null && it.hasAudio }
                }.first()
            }
            val archivedTrack = archived.tracks.single()
            assertEquals(TranscriptStatus.RECOGNIZED, archivedTrack.status)
            assertTrue(archivedTrack.caption.text.contains("我的研究"))
            assertNull(archivedTrack.draftAudioName)
            assertEquals(track.id, archivedTrack.id)
            PhotoContainer.verify(File(app.filesDir, "library/" + first.id + "/" + archived.imageName))

            val other = library.add(draft.copy(name = "library-second.png"))
            second = other
            val caption = "这是第二张照片的字幕。"
            library.editTranscript(other.id, null, caption, "")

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
                untilDisplayed(screen, archivedTrack.caption.text)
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
    fun openingAnUpdateFromTheLauncherOrFileManagerShowsTheAlbum() {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val shared = app.cache.shareWorkspace()
        try {
            val archive = File(shared, "opaque-update.bin").apply { writeText("update") }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", archive, "update.apk")
            val launch = checkNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
            val attachment = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/octet-stream")
                .setPackage(app.packageName).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            for (intent in listOf(launch, attachment)) {
                ActivityScenario.launch<MainActivity>(intent).use { screen ->
                    untilDisplayed(screen, app.getString(R.string.my_album))
                    val deadline = SystemClock.elapsedRealtime() + 1_200
                    do {
                        screen.onActivity { activity ->
                            assertNull(activity.window.decorView.findText(app.getString(R.string.open_photo_failed)))
                            assertNull(activity.window.decorView.findText(app.getString(R.string.invalid_phonograph_file)))
                        }
                        SystemClock.sleep(50)
                    } while (SystemClock.elapsedRealtime() < deadline)
                }
            }
        } finally {
            app.cache.discard(shared)
        }
    }

    @Test
    fun opensPhonographFromGenericViewIntentAndReusesIdenticalOriginal() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val source = temp.newFile("source.png")
        Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.MAGENTA)
            source.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        val audio = temp.newFile("recording.m4a")
        app.assets.open(OnboardingPhoto.audioAsset(1)).use { input -> audio.outputStream().use { input.copyTo(it) } }
        val caption = PhotoCaption("从附件打开的字幕")
        val track = AudioTrack("external-track", 1, Audio.durationMs(audio), null, TranscriptStatus.EDITED, caption)
        val shared = app.cache.shareWorkspace()
        val name = "external-${shared.name}.bin"
        val renamed = "renamed-${shared.name}.pph"
        val savedName = "saved-${shared.name}.png"
        val testNames = setOf(name, renamed, savedName)
        fun view(uri: Uri, mime: String) = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .setPackage(app.packageName).addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        fun resolves(intent: Intent) = intent.resolveActivity(app.packageManager)?.packageName == app.packageName
        fun uri(file: File) = FileProvider.getUriForFile(app, "${app.packageName}.files", file)

        try {
            val wechatProviders = listOf("com.tencent.mm.external.fileprovider", "com.tencent.mm.external.openfileprovider")
            for (provider in wechatProviders) {
                val opaque = Uri.parse("content://$provider/attachment/12345")
                assertTrue(resolves(view(opaque, "application/octet-stream")))
                assertTrue(resolves(view(opaque, "application/x-unknown-attachment")))
                assertTrue(resolves(view(opaque, "*/*")))
            }
            assertFalse(resolves(view(Uri.parse("content://outside.provider/files/12345"), "application/pdf")))

            val attachment = File(shared, name)
            PhotoStore(app).stage(source, listOf(TrackRecording(track, audio)), attachment, photoTakenAt = null)
            val external = view(uri(attachment), "application/octet-stream")
            assertTrue(resolves(external))
            val imported = ActivityScenario.launch<MainActivity>(external).use { screen ->
                photoViewport(screen, name)
                val imported = app.library.photos.first().single { it.name == name }
                assertEquals(caption, imported.tracks.single().caption)
                app.library.openAudio(imported.id, imported.tracks.single().id).use {
                    assertArrayEquals(audio.readBytes(), it.file.readBytes())
                }
                assertNotNull(imported.imageFingerprint)
                imported
            }

            val cacheProbe = temp.newFolder()
            val cached = app.library.importForViewing(uri(attachment), cacheProbe, capturedAt = null, requireContainer = true)
                as PhotoLibrary.ViewingImport.Saved
            assertEquals(imported.id, cached.photo.id)
            assertTrue("A cached attachment should open without staging", cacheProbe.list().orEmpty().isEmpty())

            val otherAudio = temp.newFile("updated-recording.m4a")
            app.assets.open(OnboardingPhoto.audioAsset(2)).use { input ->
                otherAudio.outputStream().use { input.copyTo(it) }
            }
            val changedTrack = track.copy(durationMs = Audio.durationMs(otherAudio), caption = PhotoCaption("重新分享的字幕"))
            val changedAttachment = File(shared, renamed)
            PhotoStore(app).stage(source, listOf(TrackRecording(changedTrack, otherAudio)), changedAttachment, photoTakenAt = null)
            val reopen = view(uri(changedAttachment), "application/octet-stream")
            ActivityScenario.launch<MainActivity>(reopen).use { screen ->
                photoViewport(screen, name)
                val reused = app.library.photos.first().single { it.name in testNames }
                assertEquals(imported.id, reused.id)
                assertEquals(caption, reused.tracks.single().caption)
                app.library.openAudio(reused.id, reused.tracks.single().id).use {
                    assertArrayEquals(audio.readBytes(), it.file.readBytes())
                }
            }
            app.library.delete(imported.id)

            val legacyDraft = (PhotoStore(app).import(Uri.fromFile(attachment), temp.newFolder()) as PhotoStore.Import.Ready)
                .draft.copy(name = savedName)
            val legacy = app.library.add(legacyDraft)
            withTimeout(30_000) {
                app.library.photos.mapNotNull { photos ->
                    photos.firstOrNull { it.id == legacy.id && it.pendingWork == null }
                }.first()
            }
            assertNull(legacy.imageFingerprint)
            ActivityScenario.launch<MainActivity>(reopen).use { screen ->
                photoViewport(screen, savedName)
                val reused = app.library.photos.first().single { it.name in testNames }
                assertEquals(legacy.id, reused.id)
                assertEquals(caption, reused.tracks.single().caption)
                assertEquals(imported.imageFingerprint, reused.imageFingerprint)
            }

            val replacement = temp.newFile("replacement.png")
            Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.CYAN)
                replacement.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
                recycle()
            }
            PhotoStore(app).stage(replacement, listOf(TrackRecording(changedTrack, otherAudio)), changedAttachment, photoTakenAt = null)
            ActivityScenario.launch<MainActivity>(reopen).use { screen ->
                photoViewport(screen, renamed)
                val newPhoto = app.library.photos.first().single { it.name == renamed }
                assertNotEquals(imported.imageFingerprint, newPhoto.imageFingerprint)
                assertEquals(changedTrack.caption, newPhoto.tracks.single().caption)
            }

            val invalid = source.copyTo(File(shared, "missing-${shared.name}.bin"))
            ActivityScenario.launch<MainActivity>(view(uri(invalid), "application/octet-stream")).use { screen ->
                untilDisplayed(screen, app.getString(R.string.invalid_phonograph_file))
            }
            assertFalse(app.library.photos.first().any { it.name == invalid.name })
        } finally {
            app.library.photos.first().filter { it.name in testNames }.forEach { app.library.delete(it.id) }
            app.cache.discard(shared)
        }
    }

    @Test
    fun exportsAndSharesSelectedTrackAsVideoAndAllTracksAsPhonographFile() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val library = app.library
        val store = PhotoStore(app)
        val source = temp.newFile("export.png")
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.RED)
            clipRect(0, 120, 320, 240)
            drawColor(Color.BLUE)
        }
        source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val recordings = (1..2).map { number ->
            val audio = temp.newFile("export-track-$number.m4a")
            app.assets.open(OnboardingPhoto.audioAsset(number)).use { input -> audio.outputStream().use { input.copyTo(it) } }
            val caption = PhotoCaption("音轨 $number", "第 $number 条录音", CaptionBounds(0.1f, 0.65f, 0.8f, 0.25f, rotation = 90f))
            TrackRecording(AudioTrack("track-$number", number, Audio.durationMs(audio), null, TranscriptStatus.EDITED, caption), audio)
        }
        val draft = (store.import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val photo = library.add(draft.copy(recordings = recordings))
        try {
            val saved = temp.newFile("export.pph")
            library.export(photo.id, Uri.fromFile(saved), gallery = false)
            val restored = (store.import(Uri.fromFile(saved), temp.newFolder()) as PhotoStore.Import.Ready).draft
            assertArrayEquals(source.readBytes(), restored.image.readBytes())
            assertEquals(recordings.map { it.track.caption }, restored.recordings.map { it.track.caption })
            recordings.zip(restored.recordings).forEach { (expected, actual) ->
                assertArrayEquals(expected.audio.readBytes(), actual.audio.readBytes())
            }

            val selected = recordings.last()
            val video = temp.newFile("export.mp4")
            library.exportVideo(photo.id, selected.track.id, Uri.fromFile(video))
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(video.absolutePath)
                val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                assertEquals(setOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_AUDIO_AAC),
                    formats.map { it.getString(MediaFormat.KEY_MIME) }.toSet())
                formats.forEach { format ->
                    assertEquals(selected.track.durationMs.toDouble(), format.getLong(MediaFormat.KEY_DURATION) / 1000.0, 100.0)
                }
            } finally {
                extractor.release()
            }
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(video.absolutePath)
                val frame = checkNotNull(reader.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC))
                try {
                    assertTrue(Color.red(frame.getPixel(20, 20)) > 150)
                    assertTrue(Color.blue(frame.getPixel(20, 165)) > 150)
                    assertTrue(Color.blue(frame.getPixel(260, 165)) > 150)
                    assertTrue(Color.blue(frame.getPixel(160, 210)) < 100)
                    assertTrue("Rotated caption text is visible", (15..60).any { y ->
                        (150..170).any { x -> Color.green(frame.getPixel(x, y)) > 170 }
                    })
                } finally {
                    frame.recycle()
                }
            } finally {
                reader.release()
            }

            val outgoing = Channel<Intent>(2)
            val monitor = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                    if (intent.action != Intent.ACTION_SEND || intent.`package` != "com.tencent.mm") return null
                    outgoing.trySend(Intent(intent))
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
            }
            instrumentation.addMonitor(monitor)
            try {
                ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                    untilDisplayed(screen, photo.name)
                    screen.onActivity { it.showPhoto(photo.id) }
                    photoViewport(screen, photo.name)
                    val nearby = app.getString(R.string.nearby_share)
                    val shareTitle = app.getString(R.string.share_options)
                    val shareVideo = app.getString(R.string.share_video_to_wechat)
                    val shareFile = app.getString(R.string.share_phonograph_to_wechat)
                    fun openShareMenu() {
                        screen.onActivity { assertTrue(it.findViewById<View>(R.id.photo_more).performClick()) }
                        clickDialogButton(app.getString(R.string.photo_actions), shareTitle, shareTitle)
                    }

                    openShareMenu()
                    clickDialogButton(shareTitle, shareVideo, nearby, click = false)
                    clickDialogButton(shareTitle, shareFile, shareFile)
                    val fileIntent = withTimeout(15_000) { outgoing.receive() }
                    assertEquals("application/octet-stream", fileIntent.type)
                    assertTrue(fileIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                    val fileUri = checkNotNull(fileIntent.clipData).getItemAt(0).uri
                    assertTrue(fileUri.lastPathSegment.orEmpty().endsWith(".pph"))
                    val shared = (store.import(fileUri, temp.newFolder()) as PhotoStore.Import.Ready).draft
                    assertEquals(recordings.map { it.track.caption }, shared.recordings.map { it.track.caption })

                    openShareMenu()
                    clickDialogButton(shareTitle, shareVideo, shareVideo)
                    val trackTitle = app.getString(R.string.select_video_track)
                    val secondTrack = "2. ${selected.track.caption.title}"
                    clickDialogButton(trackTitle, secondTrack, secondTrack)
                    val videoIntent = withTimeout(30_000) { outgoing.receive() }
                    assertEquals("video/mp4", videoIntent.type)
                    assertTrue(videoIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                    val videoUri = checkNotNull(videoIntent.clipData).getItemAt(0).uri
                    assertTrue(videoUri.lastPathSegment.orEmpty().endsWith(".mp4"))
                    val sharedVideo = MediaMetadataRetriever()
                    try {
                        sharedVideo.setDataSource(app, videoUri)
                        val duration = checkNotNull(sharedVideo.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
                        assertEquals(selected.track.durationMs.toDouble(), duration.toDouble(), 100.0)
                    } finally {
                        sharedVideo.release()
                    }
                }
            } finally {
                instrumentation.removeMonitor(monitor)
                outgoing.close()
            }
        } finally {
            library.delete(photo.id)
        }
    }

    @Test
    fun photoActionsRetranscribeAndDeleteSelectedRecordingWithItsCaption() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val library = app.library
        val source = temp.newFile("recording-actions.png")
        Bitmap.createBitmap(96, 72, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.CYAN)
            source.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        val draft = (PhotoStore(app).import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val audio = temp.newFile("recording-actions.m4a")
        val wave = WaveReader.readWave(instrumentation.context.assets, "mandarin.wav")
        encodeAac(wave.samples, wave.sampleRate, audio)
        val duration = Audio.durationMs(audio)
        val first = AudioTrack("edit-target", 1, duration, null, TranscriptStatus.EDITED, PhotoCaption("原字幕", "待删除音轨"))
        val second = AudioTrack("audio-only", 2, duration, null, TranscriptStatus.FAILED, PhotoCaption(title = "保留音轨"))
        val entry = library.add(draft.copy(recordings = listOf(TrackRecording(first, audio), TrackRecording(second, audio))))

        suspend fun archived(predicate: (LibraryPhoto) -> Boolean): LibraryPhoto = withTimeout(90_000) {
            library.photos.mapNotNull { photos ->
                photos.firstOrNull { it.id == entry.id && it.pendingWork == null && predicate(it) }
            }.first()
        }

        try {
            archived { it.tracks.size == 2 }
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                untilDisplayed(screen, "recording-actions.png")
                screen.onActivity { it.showPhoto(entry.id) }
                setCaptions(screen, true)
                untilDisplayed(screen, "原字幕")

                fun openActions() {
                    screen.onActivity { assertTrue(it.findViewById<View>(R.id.photo_more).performClick()) }
                    clickDialogButton("照片操作", "文件详情", "文件详情", click = false)
                }

                fun assertActionHidden(label: String) {
                    assertFalse(appWindowRoots().any { root ->
                        root.findAccessibilityNodeInfosByText(label).any { it.text?.toString() == label && it.isVisibleToUser }
                    })
                }

                openActions()
                assertActionHidden("重新转录")
                clickDialogButton("照片操作", "编辑字幕", "编辑字幕")
                clickDialogButton("编辑字幕", "原字幕", "重新转录")
                archived { it.tracks.first().caption.text.contains("我的研究") }
                untilDisplayed(screen, "转录后的字幕") { it.contains("我的研究") }

                openActions()
                clickDialogButton("照片操作", "删除录音和字幕", "删除录音和字幕")
                clickDialogButton("选择要删除的音轨", "2. 保留音轨", "1. 待删除音轨")
                clickDialogButton("删除这条录音和字幕？", "待删除音轨", "删除")
                val remaining = archived { it.tracks.map(AudioTrack::id) == listOf(second.id) }
                assertEquals(second, remaining.tracks.single())
                val remainingFile = File(app.filesDir, "library/${entry.id}/${remaining.imageName}")
                val payload = checkNotNull(PhotoContainer.open(remainingFile, temp.newFolder()).payload)
                assertEquals(setOf(2), payload.audio.keys)
                assertArrayEquals(audio.readBytes(), payload.audio.getValue(2).readBytes())
                assertFalse(payload.transcript.toString(Charsets.UTF_8).contains("我的研究"))

                openActions()
                assertActionHidden("编辑字幕")
                clickDialogButton("照片操作", "删除录音和字幕", "删除录音和字幕")
                clickDialogButton("删除这条录音和字幕？", "保留音轨", "删除")
                val static = archived { !it.hasAudio }
                assertFalse(static.hasAudio)
                assertTrue(static.standaloneCaption.text.isBlank())
                val stillPhoto = File(app.filesDir, "library/${entry.id}/${static.imageName}")
                assertArrayEquals(source.readBytes(), stillPhoto.readBytes())

                openActions()
                assertActionHidden("编辑字幕")
                assertActionHidden("删除录音和字幕")
            }
        } finally {
            library.delete(entry.id)
        }
    }

    @Test
    fun trackChoicesKeepNumbersOnOverwriteAndSurviveExport() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val library = app.library
        val store = PhotoStore(app)
        val source = temp.newFile("multi-track.png")
        Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.DKGRAY)
            source.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        val draft = (store.import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val audio = temp.newFile("multi-track.m4a")
        val wave = WaveReader.readWave(instrumentation.context.assets, "mandarin.wav")
        encodeAac(wave.samples, wave.sampleRate, audio)
        val duration = Audio.durationMs(audio)
        val date = 1_700_000_000_000L
        val bounds = CaptionBounds(0.12f, 0.2f, 0.4f, 0.35f, rotation = -12f)
        val captions = listOf("第 1 条字幕", "覆盖后的字幕", "第三条字幕正文。".repeat(180), "第四条字幕正文。".repeat(180))
        val entry = library.add(draft)
        try {
            val trackIds = (1..4).map { number ->
                val saved = library.saveRecording(entry.id, audio, duration, date + number * 60_000L)
                val track = saved.tracks.last()
                assertEquals(number, track.number)
                val text = if (number == 2) "被覆盖的字幕" else captions[number - 1]
                library.editTranscript(entry.id, track.id, text, if (number == 2) "自定义标题" else "")
                track.id
            }
            assertTrue(runCatching { library.saveRecording(entry.id, audio, duration, date) }.exceptionOrNull() is IOException)

            library.saveCaptionEdits(entry.id, mapOf(trackIds[1] to bounds))
            val replacement = library.saveRecording(entry.id, audio, duration, date + 600_000, trackIds[1])
            assertEquals(listOf(1, 2, 3, 4), replacement.tracks.map { it.number })
            val second = replacement.tracks[1]
            assertTrue(second.id != trackIds[1])
            assertEquals("自定义标题", second.caption.title)
            assertEquals(bounds, second.caption.bounds)
            assertEquals(trackIds.filterIndexed { index, _ -> index != 1 },
                replacement.tracks.filter { it.number != 2 }.map { it.id })
            library.editTranscript(entry.id, second.id, captions[1], "自定义标题")

            val archived = withTimeout(90_000) {
                library.photos.mapNotNull { photos -> photos.firstOrNull { it.id == entry.id && it.pendingWork == null } }.first()
            }
            for (track in archived.tracks) {
                library.openAudio(entry.id, track.id).use { assertArrayEquals(audio.readBytes(), it.file.readBytes()) }
            }
            val (export, _) = library.share(entry.id)
            val imported = (store.import(Uri.fromFile(export), temp.newFolder()) as PhotoStore.Import.Ready).draft
            assertEquals(archived.tracks.map { it.copy(id = "") }, imported.recordings.map { it.track.copy(id = "") })

            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                untilDisplayed(screen, "multi-track.png")
                screen.onActivity { it.showPhoto(entry.id) }
                photoViewport(screen, "multi-track.png")
                setCaptions(screen, true)
                captions.forEach { untilDisplayed(screen, it) }

                val selectionTitle = "选择显示的字幕"
                val trackTitle = "2. 自定义标题"
                val dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                val trackDate = "1. ${dates.format(Date(date + 60_000L))}"
                fun openSelection() {
                    screen.onActivity { assertTrue(it.findViewById<View>(R.id.caption_toggle).performLongClick()) }
                }
                fun dismissSelectionWithBack() {
                    val deadline = SystemClock.elapsedRealtime() + 5_000
                    do {
                        val focusedPicker = instrumentation.uiAutomation.windows.any { window ->
                            window.isFocused &&
                                window.root?.findAccessibilityNodeInfosByText(selectionTitle)?.isNotEmpty() == true
                        }
                        if (focusedPicker) {
                            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                            photoViewport(screen, "multi-track.png")
                            return
                        }
                        SystemClock.sleep(50)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    throw AssertionError("Caption picker did not receive window focus")
                }
                val viewerBounds = Rect()
                screen.onActivity {
                    assertTrue(it.findViewById<View>(R.id.photo_pager).getGlobalVisibleRect(viewerBounds))
                }
                val sampleX = viewerBounds.left + viewerBounds.width() / 8
                val sampleY = viewerBounds.top + viewerBounds.height() / 6
                fun sampleBackdrop(): Int {
                    val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                    return try {
                        screenshot.getPixel(sampleX, sampleY)
                    } finally {
                        screenshot.recycle()
                    }
                }
                val backdropDeadline = SystemClock.elapsedRealtime() + 5_000
                val viewerColors = setOf(viewerColor, Color.DKGRAY)
                var backdrop = sampleBackdrop()
                while (backdrop !in viewerColors && SystemClock.elapsedRealtime() < backdropDeadline) {
                    SystemClock.sleep(50)
                    backdrop = sampleBackdrop()
                }
                assertTrue("The photo or viewer backdrop should be fully visible", backdrop in viewerColors)
                openSelection()
                checkCaptionChoice(trackDate, checked = true)
                val popupBounds = Rect().apply {
                    checkNotNull(appWindowRoots().firstOrNull {
                        it.findAccessibilityNodeInfosByText(selectionTitle).isNotEmpty()
                    }).getBoundsInScreen(this)
                }
                assertTrue(popupBounds.width() < viewerBounds.width())
                assertTrue(popupBounds.bottom > viewerBounds.bottom - viewerBounds.height() / 5)
                assertEquals(backdrop, sampleBackdrop())
                checkCaptionChoice(trackTitle, checked = true, toggle = true)
                untilHidden(screen, captions[1])
                untilDisplayed(screen, captions[0])
                untilDisplayed(screen, captions[2])
                untilDisplayed(screen, captions[3])
                screen.onActivity {
                    val model = ViewModelProvider(it)[EditorViewModel::class.java]
                    assertTrue(model.hiddenCaptionNumbers(entry.id).isEmpty())
                }
                val outside = SystemClock.uptimeMillis()
                sendTouch(outside, MotionEvent.ACTION_DOWN, sampleY.toFloat(), sampleX.toFloat())
                sendTouch(outside, MotionEvent.ACTION_UP, sampleY.toFloat(), sampleX.toFloat())
                untilDisplayed(screen, captions[1])

                openSelection()
                checkCaptionChoice(trackTitle, checked = true, toggle = true)
                clickDialogButton(selectionTitle, trackTitle, "完成")
                screen.recreate()
                untilDisplayed(screen, captions[0])
                untilHidden(screen, captions[1])
                openSelection()
                checkCaptionChoice(trackDate, checked = true)
                checkCaptionChoice(trackTitle, checked = false, toggle = true)
                untilDisplayed(screen, captions[1])
                dismissSelectionWithBack()
                untilHidden(screen, captions[1])

                openSelection()
                checkCaptionChoice(trackTitle, checked = false, toggle = true)
                clickDialogButton(selectionTitle, trackTitle, "完成")
                captions.forEach { untilDisplayed(screen, it) }

                setCaptions(screen, false)
                untilHidden(screen, captions[0])
                openSelection()
                captions.forEach { untilDisplayed(screen, it) }
                dismissSelectionWithBack()
                untilHidden(screen, captions[0])
                setCaptions(screen, true)
                captions.forEach { untilDisplayed(screen, it) }

                val areas = captions.map { captionArea(screen, it) }
                areas.forEachIndexed { index, area ->
                    assertTrue(areas.drop(index + 1).none { Rect.intersects(area, it) })
                }
                screen.onActivity { assertTrue(it.findViewById<View>(R.id.photo_playback).performClick()) }
                clickDialogButton("选择播放音轨", "1.", "2. 自定义标题")
                captions.forEach { untilDisplayed(screen, it) }
                screen.onActivity { activity ->
                    assertNull(activity.window.decorView.findText { "自定义标题" in it })
                }
                untilPlaybackStarts(screen)

                val edit = enterCaptionEdit(screen, captions[1])
                assertEquals(areas[1], edit)
                moveCaptionTouch(edit.exactCenterX(), edit.exactCenterY(), edit.width() * 0.2f, 0f)
                screen.onActivity { assertTrue(it.window.decorView.findText("完成")?.performClick() == true) }
                val moved = withTimeout(5_000) {
                    library.photos.mapNotNull { photos ->
                        photos.firstOrNull { it.id == entry.id }
                            ?.takeIf { it.tracks[1].caption.bounds != bounds }
                    }.first()
                }
                assertEquals(archived.tracks[0].caption.bounds, moved.tracks[0].caption.bounds)
                assertEquals(archived.tracks[2].caption.bounds, moved.tracks[2].caption.bounds)
                assertTrue(checkNotNull(moved.tracks[1].caption.bounds).left > bounds.left)

                enterCaptionEdit(screen, captions[1])
                tapCaption(captionControlArea(screen, R.string.rotate_caption))
                tapCaption(captionArea(screen, captions[0]))
                tapCaption(captionControlArea(screen, R.string.delete_caption))
                untilHidden(screen, captions[0])
                screen.onActivity { assertTrue(it.window.decorView.findText("完成")?.performClick() == true) }
                val edited = withTimeout(5_000) {
                    library.photos.mapNotNull { photos ->
                        photos.firstOrNull { it.id == entry.id && it.tracks[0].caption.text.isEmpty() }
                    }.first()
                }
                assertEquals(moved.tracks.map { it.id }, edited.tracks.map { it.id })
                assertEquals(moved.tracks[0].caption.title, edited.tracks[0].caption.title)
                assertEquals(bounds.rotation + 15f, checkNotNull(edited.tracks[1].caption.bounds).rotation, 0.01f)
                assertEquals(moved.tracks[2].caption, edited.tracks[2].caption)
                screen.recreate()
                untilDisplayed(screen, captions[1])
                untilHidden(screen, captions[0])
                screen.onActivity {
                    val box = it.window.decorView.findText(captions[1])?.parent as View
                    assertEquals(bounds.rotation + 15f, box.rotation, 0.01f)
                }
                setCaptions(screen, false)
                captions.forEach { untilHidden(screen, it) }

                screen.onActivity { assertTrue(it.findViewById<View>(R.id.record_photo).performClick()) }
                clickDialogButton("再次录音", "已达到 4 条音轨上限。", "覆盖音轨")
                clickDialogButton("选择要覆盖的音轨", "2. 自定义标题", "2. 自定义标题", click = false)
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            }
        } finally {
            library.delete(entry.id)
        }
    }

    @Test
    fun captionLongPressMovesAndResizesThenFitsEditsIntoRememberedBounds() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val source = temp.newFile("caption-position.png")
        Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.DKGRAY)
            source.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        val library = app.library
        val store = PhotoStore(app)
        val draft = (store.import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val photo = library.add(draft)
        val text = "这是一条需要在字幕框内换行的字幕。".repeat(160)
        val shortText = "短字幕"
        val original = CaptionBounds(0.12f, 0.2f, 0.5f, 0.4f)
        try {
            library.editTranscript(photo.id, null, shortText, "")
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                untilDisplayed(screen, "caption-position.png")
                screen.onActivity { it.showPhoto(photo.id) }
                setCaptions(screen, true)
                untilDisplayed(screen, shortText)
                val initialArea = captionArea(screen)
                assertEquals(initialArea, enterCaptionEdit(screen))
                screen.onActivity { assertTrue(it.window.decorView.findText("取消")?.performClick() == true) }

                library.saveCaptionEdits(photo.id, mapOf(null to original))
                library.editTranscript(photo.id, null, text, "")
                untilDisplayed(screen, text)
                val area = captionArea(screen)
                val edit = enterCaptionEdit(screen)
                assertEquals(area, edit)
                val distance = minOf(edit.width(), edit.height()) * 0.16f
                moveCaptionTouch(edit.exactCenterX(), edit.exactCenterY(), distance, distance)
                val moved = captionArea(screen)
                moveCaptionTouch(moved.right - 8f, moved.exactCenterY(), -distance, 0f)
                val narrower = captionArea(screen)
                moveCaptionTouch(narrower.exactCenterX(), narrower.bottom - 8f, 0f, -distance)
                screen.onActivity { assertTrue(it.window.decorView.findText("完成")?.performClick() == true) }
                val saved = withTimeout(5_000) {
                    library.photos.mapNotNull { photos ->
                        photos.firstOrNull { it.id == photo.id }?.standaloneCaption?.bounds?.takeUnless { it == original }
                    }.first()
                }
                assertTrue(saved.left > original.left && saved.top > original.top)
                assertTrue(saved.width < original.width && saved.height < original.height)

                screen.recreate()
                untilDisplayed(screen, text)
                val tall = captionArea(screen)
                screen.onActivity { activity ->
                    val layout = checkNotNull(activity.window.decorView.findText(text)?.layout)
                    assertTrue(layout.getEllipsisCount(layout.lineCount - 1) > 0)
                }
                library.editTranscript(photo.id, null, shortText, "")
                untilDisplayed(screen, shortText)
                val short = captionArea(screen)
                assertEquals(tall.left, short.left)
                assertEquals(tall.top, short.top)
                assertEquals(tall.width(), short.width())
                assertTrue(short.height() < tall.height())
                assertEquals(short, enterCaptionEdit(screen))

                moveCaptionTouch(short.exactCenterX(), short.exactCenterY(), 0f, short.height() / 2f)
                val movedShort = captionArea(screen)
                assertTrue(movedShort.top > short.top)
                assertEquals(short.height(), movedShort.height())
                screen.onActivity { assertTrue(it.window.decorView.findText("完成")?.performClick() == true) }
                val movedBounds = withTimeout(5_000) {
                    library.photos.mapNotNull { photos ->
                        photos.firstOrNull { it.id == photo.id }?.standaloneCaption?.bounds?.takeUnless { it == saved }
                    }.first()
                }
                assertEquals(saved.height, movedBounds.height, 0.003f)
            }
        } finally {
            library.delete(photo.id)
        }
    }

    private fun untilPhotoFocused(screen: ActivityScenario<MainActivity>) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        var focused = false
        do {
            screen.onActivity { focused = it.hasWindowFocus() }
            if (focused) break
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        assertTrue("The photo window must have focus before a caption gesture", focused)
    }

    private fun enterCaptionEdit(screen: ActivityScenario<MainActivity>, text: String? = null): Rect {
        untilPhotoFocused(screen)
        val area = captionArea(screen, text)
        val down = SystemClock.uptimeMillis()
        sendTouch(down, MotionEvent.ACTION_DOWN, area.exactCenterY(), area.exactCenterX())
        SystemClock.sleep(1_100)
        sendTouch(down, MotionEvent.ACTION_UP, area.exactCenterY(), area.exactCenterX())
        untilDisplayed(screen, instrumentation.targetContext.getString(R.string.caption_gesture_help))
        return captionArea(screen, text)
    }

    private fun captionArea(screen: ActivityScenario<MainActivity>, text: String? = null): Rect {
        val bounds = Rect()
        screen.onActivity { activity ->
            val overlay = if (text == null) activity.findViewById<View>(R.id.caption_overlay)
                else activity.window.decorView.findText(text)?.parent as? View
            assertTrue(overlay?.getGlobalVisibleRect(bounds) == true)
        }
        return bounds
    }

    private fun MainActivity.captionControl(label: Int): View {
        val matches = arrayListOf<View>()
        window.decorView.findViewsWithText(matches, getString(label), View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        return matches.single { it.isShown }
    }

    private fun captionControlArea(screen: ActivityScenario<MainActivity>, label: Int): Rect {
        val area = Rect()
        screen.onActivity { assertTrue(it.captionControl(label).getGlobalVisibleRect(area)) }
        return area
    }

    private fun tapCaption(area: Rect) = moveCaptionTouch(area.exactCenterX(), area.exactCenterY(), 0f, 0f)

    private fun moveCaptionTouch(x: Float, y: Float, dx: Float, dy: Float) {
        val down = SystemClock.uptimeMillis()
        sendTouch(down, MotionEvent.ACTION_DOWN, y, x)
        for (step in 1..8) {
            SystemClock.sleep(16)
            sendTouch(down, MotionEvent.ACTION_MOVE, y + dy * step / 8, x + dx * step / 8)
        }
        sendTouch(down, MotionEvent.ACTION_UP, y + dy, x + dx)
        instrumentation.waitForIdleSync()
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
    fun settingsPersistsCaptionNumberStyle() {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val original = app.captionNumberStyle
        try {
            app.captionNumberStyle = CaptionNumberStyle.ARABIC
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                openAlbumMenuItem(screen, "设置", R.id.settingsFragment)
                untilDisplayed(screen, "尺寸数字写法 · 阿拉伯数字（70）")
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.caption_number_style).performClick())
                }
                clickDialogButton("尺寸数字写法", "阿拉伯数字（70）", "中文数字（七十）")
                assertEquals(CaptionNumberStyle.CHINESE, app.captionNumberStyle)
                screen.recreate()
                untilDisplayed(screen, "尺寸数字写法 · 中文数字（七十）")
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.caption_number_style).performClick())
                }
                clickDialogButton("尺寸数字写法", "中文数字（七十）", "阿拉伯数字（70）")
                assertEquals(CaptionNumberStyle.ARABIC, app.captionNumberStyle)
            }
        } finally {
            app.captionNumberStyle = original
        }
    }

    @Test
    fun albumShowsSeparateIconButtonsForCameraAndAddingPhotos() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val cameraRequests = Channel<Unit>(1)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                val opensCamera = intent.component?.className == CameraActivity::class.java.name
                val requestsCameraPermission = intent.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES")
                    .orEmpty().contains(android.Manifest.permission.CAMERA)
                if (!opensCamera && !requestsCameraPermission) return null
                cameraRequests.trySend(Unit)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                untilDisplayed(screen, "我的相册")
                screen.onActivity { activity ->
                    val camera = activity.findViewById<ImageButton>(R.id.album_take_photo)
                    val add = activity.findViewById<ImageButton>(R.id.album_add_photo)
                    assertEquals("拍照", camera.contentDescription)
                    assertEquals("添加照片", add.contentDescription)
                    assertNotNull(camera.drawable)
                    assertNotNull(add.drawable)
                    assertEquals(camera.top, add.top)
                    assertTrue(camera.right <= add.left)
                    assertTrue(add.performClick())
                }
                clickDialogButton("添加照片", "选照片", "打开文件", click = false)
                assertFalse(appWindowRoots().any { root ->
                    root.findAccessibilityNodeInfosByText("拍照").any { it.text?.toString() == "拍照" && it.isVisibleToUser }
                })
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)

                screen.onActivity { activity ->
                    val model = ViewModelProvider(activity)[EditorViewModel::class.java]
                    val previousMode = model.cameraMode
                    try {
                        model.cameraMode = CameraMode.IN_APP
                        assertTrue(activity.findViewById<View>(R.id.album_take_photo).performClick())
                    } finally {
                        model.cameraMode = previousMode
                    }
                }
                withTimeout(5_000) { cameraRequests.receive() }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            cameraRequests.close()
        }
    }

    @Test
    fun systemBackReturnsToAlbumAfterEachDrawerDestination() {
        val app = instrumentation.targetContext
        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
            for (destination in listOf(R.id.settingsFragment, R.id.aboutFragment)) {
                untilDisplayed(screen, "我的相册")
                screen.onActivity { activity ->
                    activity.findViewById<DrawerLayout>(R.id.album_drawer).openDrawer(GravityCompat.START, false)
                }
                instrumentation.waitForIdleSync()
                screen.onActivity { activity ->
                    val drawer = activity.findViewById<DrawerLayout>(R.id.album_drawer)
                    assertTrue(drawer.isDrawerOpen(GravityCompat.START))
                    assertTrue(drawer.findViewById<View>(destination).performClick())
                    assertFalse("Drawer still visible as navigation starts", drawer.isDrawerVisible(GravityCompat.START))
                }
                untilHidden(screen, "我的相册")
                untilDisplayed(screen, if (destination == R.id.settingsFragment) "播放" else "离线转写模型")
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                untilDisplayed(screen, "我的相册")
            }
        }
    }

    @Test
    fun albumMenuPersistsPlaybackPreferenceAndClearsOnlyAvailableCache() = runBlocking {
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
        val saved = app.library.add(draft)
        val storedImage = File(app.filesDir, "library/" + saved.id + "/" + saved.imageName)
        try {
            app.library.editTranscript(saved.id, null, "已保存的字幕", "")
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                openAlbumMenuItem(screen, "关于", R.id.aboutFragment)
                untilDisplayed(screen, "版本", match = { it.startsWith("版本 ") })
                untilDisplayed(screen, "离线转写模型")
                screen.onActivity { activity ->
                    val body = activity.findViewById<TextView>(R.id.about_version).parent as View
                    (body.parent as ScrollView).scrollTo(0, body.height)
                    assertTrue(activity.window.decorView.findText("查看模型来源与许可证")?.performClick() == true)
                }
                clickDialogButton("模型来源与许可证", "Version 2.0, January 2004", "关闭", click = false)
                clickDialogButton("模型来源与许可证", "哈尔滨工业大学与科大讯飞联合实验室", "关闭", click = false)
                clickDialogButton("模型来源与许可证", "Fabian Giesen, 2016", "关闭")
                screen.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                untilDisplayed(screen, "我的相册")
                openAlbumMenuItem(screen, "设置", R.id.settingsFragment)
                screen.onActivity { activity ->
                    val speed = activity.findViewById<MaterialButton>(R.id.playback_seek_speed)
                    assertTrue(speed.text.toString().endsWith("2x"))
                    assertTrue(speed.performClick())
                }
                clickDialogButton("快进速度", "1.5x", "3x")
                screen.recreate()
                untilDisplayed(screen, "快进速度 · 3x")
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.playback_seek_speed).performClick())
                }
                clickDialogButton("快进速度", "4x", "2x")
                screen.onActivity { activity ->
                    val body = activity.findViewById<View>(R.id.clear_cache).parent as View
                    (body.parent as ScrollView).scrollTo(0, body.height)
                }
                untilDisplayed(screen, "可清理缓存（大写单位）", match = {
                    it.startsWith("可清理缓存 · ") && it.substringAfter(" · ").none(Char::isLowerCase)
                })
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
            assertEquals("已保存的字幕", app.library.photos.first().first { it.id == saved.id }.standaloneCaption.text)
        } finally {
            app.cache.discard(active)
            app.cache.discard(share)
            app.library.delete(saved.id)
        }
    }

    @Test
    fun albumCircleSwipeSelectsAndClearsWhilePhotoSwipeScrolls(): Unit = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        val source = temp.newFile("gesture.png")
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val ids = mutableSetOf<String>()
        try {
            repeat(30) {
                val draft = (PhotoStore(app).import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
                ids += app.library.add(draft).id
            }
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                untilDisplayed(screen, "我的相册")
                val touch = instrumentation.uiAutomation
                fun swipe(from: Pair<Int, Int>, to: Pair<Int, Int>, duration: Int) {
                    touch.executeShellCommand("input swipe ${from.first} ${from.second} ${to.first} ${to.second} $duration")
                        .use { descriptor -> android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).readBytes() }
                    instrumentation.waitForIdleSync()
                }
                lateinit var body: Pair<Int, Int>
                lateinit var firstCircle: Pair<Int, Int>
                lateinit var nextCircle: Pair<Int, Int>
                lateinit var scrollSource: Pair<Int, Int>
                lateinit var scrollTarget: Pair<Int, Int>
                var initialOffset = 0
                screen.onActivity { activity ->
                    val grid = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.album_grid)
                    val columns = (grid.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount
                    fun point(position: Int, right: Boolean = false): Pair<Int, Int> {
                        val tile = checkNotNull(grid.layoutManager?.findViewByPosition(position))
                        val location = IntArray(2)
                        tile.getLocationOnScreen(location)
                        val density = tile.resources.displayMetrics.density
                        return location[0] + (if (right) tile.width - (24 * density).toInt() else tile.width / 2) to
                            location[1] + (24 * density).toInt()
                    }
                    body = point(1)
                    firstCircle = point(0, right = true)
                    nextCircle = point(columns, right = true)
                    scrollSource = point(columns)
                    scrollTarget = point(0)
                    initialOffset = grid.computeVerticalScrollOffset()
                }
                swipe(body, body, 800)
                untilDisplayed(screen, "删除（1）")
                swipe(firstCircle, nextCircle, 650)
                untilDisplayed(screen, "删除（3）")
                swipe(firstCircle, nextCircle, 650)
                untilDisplayed(screen, "删除（1）")
                swipe(scrollSource, scrollTarget, 500)
                screen.onActivity { activity ->
                    val grid = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.album_grid)
                    assertTrue("从照片正文滑动应滚动相册", grid.computeVerticalScrollOffset() > initialOffset)
                }
                untilDisplayed(screen, "删除（1）")
                screen.onActivity { assertTrue(it.window.decorView.findText("取消")?.performClick() == true) }
            }
        } finally {
            app.library.delete(ids)
        }
    }

    @Test
    fun activeRecordingSurvivesRecreationAndSavesOneTrack(): Unit = runBlocking {
        val app = instrumentation.targetContext.applicationContext as PhotoApp
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.RECORD_AUDIO)
        val source = temp.newFile("recording-rotation.png")
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val draft = (PhotoStore(app).import(Uri.fromFile(source), temp.newFolder()) as PhotoStore.Import.Ready).draft
        val saved = app.library.add(draft)
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { screen ->
                untilDisplayed(screen, "我的相册")
                screen.onActivity { it.showPhoto(saved.id) }
                untilDisplayed(screen, "1 张照片", match = { it.matches(Regex("\\d+ / \\d+")) })
                var startedAt: Long? = null
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.record_photo).performClick())
                    startedAt = ViewModelProvider(activity)[EditorViewModel::class.java].recordingState.value?.since
                    assertNotNull(startedAt)
                }
                screen.recreate()
                untilDisplayed(screen, "已恢复的录音计时", match = { it.matches(Regex("\\d{2}:\\d{2}")) })
                SystemClock.sleep(1_100)
                screen.onActivity { activity ->
                    assertEquals(startedAt, ViewModelProvider(activity)[EditorViewModel::class.java].recordingState.value?.since)
                    val record = activity.findViewById<View>(R.id.record_photo)
                    assertEquals("停止录音", record.contentDescription)
                    assertTrue(record.performClick())
                }
                val recorded = withTimeout(15_000) {
                    app.library.photos.first { photos -> photos.any { it.id == saved.id && it.hasAudio } }
                        .first { it.id == saved.id }
                }
                assertEquals(1, recorded.tracks.size)
                assertTrue(recorded.tracks.single().durationMs >= 1_000)
            }
        } finally {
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

    @Suppress("DEPRECATION")
    private fun checkCaptionChoice(label: String, checked: Boolean, toggle: Boolean = false) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            val row = appWindowRoots().firstNotNullOfOrNull { root ->
                root.findAccessibilityNodeInfosByText(label).firstOrNull { it.isCheckable && it.isVisibleToUser }
            }
            if (row != null) {
                assertEquals("Checkbox <$label>", checked, row.isChecked)
                if (toggle) assertTrue("Checkbox <$label> could not be toggled",
                    row.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                return
            }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Caption checkbox <$label> did not appear")
    }

    private fun clickDialogButton(title: String, bodyText: String, button: String, click: Boolean = true) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            val action = appWindowRoots().firstNotNullOfOrNull { root ->
                if (root.findAccessibilityNodeInfosByText(title).isEmpty() ||
                    root.findAccessibilityNodeInfosByText(bodyText).isEmpty()
                ) null else root.findAccessibilityNodeInfosByText(button)
                    .firstOrNull { it.isVisibleToUser && (it.isClickable || it.isCheckable) }
            }
            if (action != null) {
                if (click && !action.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    assertTrue(action.isCheckable)
                    val bounds = Rect().also(action::getBoundsInScreen)
                    val down = SystemClock.uptimeMillis()
                    sendTouch(down, MotionEvent.ACTION_DOWN, bounds.exactCenterY(), bounds.exactCenterX())
                    sendTouch(down, MotionEvent.ACTION_UP, bounds.exactCenterY(), bounds.exactCenterX())
                }
                instrumentation.waitForIdleSync()
                return
            }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Dialog <$title> did not show <$bodyText> with action <$button>")
    }

    private fun appWindowRoots(): List<AccessibilityNodeInfo> {
        val automation = instrumentation.uiAutomation
        val info = automation.serviceInfo
        val flag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        if (info.flags and flag == 0) {
            info.flags = info.flags or flag
            automation.serviceInfo = info
        }
        val packageName = instrumentation.targetContext.packageName
        return (listOfNotNull(automation.rootInActiveWindow) + automation.windows.mapNotNull { it.root })
            .filter { it.packageName == packageName }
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

    private fun sendTouch(
        down: Long, action: Int, y: Float, vararg x: Float, dispatch: (MotionEvent) -> Unit = instrumentation::sendPointerSync,
    ) {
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
            dispatch(event)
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

    private fun untilPlaybackStarts(screen: ActivityScenario<MainActivity>) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            var playing = false
            screen.onActivity { activity ->
                playing = activity.findViewById<View>(R.id.photo_playback)?.contentDescription == "暂停"
            }
            if (playing) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Audio did not start")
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
