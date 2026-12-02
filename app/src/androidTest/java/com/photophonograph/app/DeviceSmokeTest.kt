package com.photophonograph.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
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
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.WaveReader
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
        val draft = original.copy(audio = audio, durationMs = duration, transcript = text,
            transcriptStatus = TranscriptStatus.RECOGNIZED)
        store.stage(draft, export)
        val reopened = (store.import(Uri.fromFile(export), temp.newFolder()) as PhotoStore.Import.Ready).draft
        assertEquals(text, reopened.transcript)
        assertEquals(duration, reopened.durationMs)
        assertEquals(TranscriptStatus.RECOGNIZED, reopened.transcriptStatus)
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
                untilDisplayed(screen, text)
                screen.onActivity { activity ->
                    val play = activity.window.decorView.findText("播放")
                    assertTrue("Playback button unavailable", play?.isEnabled == true)
                    play?.performClick()
                }
                untilDisplayed(screen, "暂停")
            }
        } finally {
            if (gallery) app.contentResolver.delete(uri, null, null)
            shared.deleteRecursively()
        }
    }

    private fun untilDisplayed(screen: ActivityScenario<MainActivity>, text: String) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            var found = false
            screen.onActivity { activity -> found = activity.window.decorView.findText(text) != null }
            if (found) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Editor did not show <$text>")
    }

    private fun View.findText(value: String): TextView? {
        if (this is TextView && isShown && text.toString() == value) return this
        if (this is ViewGroup) {
            for (index in 0 until childCount) getChildAt(index).findText(value)?.let { return it }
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
