package com.photophonograph.app

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import java.util.Locale
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: EditorViewModel by viewModels()
    private lateinit var preview: PhotoPreview
    private lateinit var name: TextView
    private lateinit var choose: Button
    private lateinit var capture: Button
    private lateinit var browse: Button
    private lateinit var editor: LinearLayout
    private lateinit var record: Button
    private lateinit var play: Button
    private lateinit var transcribe: Button
    private lateinit var save: Button
    private lateinit var text: EditText
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var clock: TextView
    private lateinit var seek: SeekBar
    private var staticCopyDialog: android.app.AlertDialog? = null
    private var player: MediaPlayer? = null
    private var playerFile: File? = null
    private var playerReady = false
    private var seeking = false
    private var updatingText = false
    private var foreground = false
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            updateTime()
            handler.postDelayed(this, 250)
        }
    }

    private val picker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { model.open(it) }
    }
    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { model.open(it) }
    }
    private val jpegDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        uri?.let { model.export(it) }
    }
    private val pngDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        uri?.let { model.export(it) }
    }
    private val camera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra(CameraActivity.PHOTO_PATH)?.let {
                val file = File(it)
                model.open(Uri.fromFile(file), file)
            }
        }
    }
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) model.startRecording() else model.message("开启麦克风权限后可以录音")
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) launchCamera() else model.message("开启相机权限后可以拍照")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(createUi())
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.ui.collect(::render) }
                launch { model.events.collect { event -> if (event is EditorViewModel.Event.Share) share(event) } }
            }
        }
        if (savedInstanceState == null) openIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openIncoming(intent)
    }

    private fun openIncoming(intent: Intent) {
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            else -> null
        }
        if (uri?.scheme == "content") model.open(uri)
    }

    private fun createUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(PAPER)
            isFillViewport = true
            clipToPadding = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(24))
        }
        scroll.addView(body, FrameLayout.LayoutParams(-1, -2))

        body.addView(label("照片留声机", 30f).apply { setTypeface(typeface, Typeface.BOLD) })
        choose = button("选照片", true) { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        capture = button("拍照") { requestCamera() }
        browse = button("打开文件") { openDocument.launch(arrayOf("image/jpeg", "image/png")) }
        body.addView(actions(choose, capture, browse), vertical(14))

        preview = PhotoPreview(this).apply { background = rounded(Color.rgb(224, 231, 225), 18) }
        body.addView(preview, LinearLayout.LayoutParams(-1, dp(300)).apply { topMargin = dp(12) })
        name = label("", 14f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        body.addView(name, vertical(9))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        body.addView(progress, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(8) })
        message = label("", 14f).apply {
            setTextColor(ACCENT)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(message, vertical(8))

        editor = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 16)
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }
        body.addView(editor, vertical(13))
        editor.addView(label("录音", 17f).apply { setTypeface(typeface, Typeface.BOLD) })
        record = button("开始录音", true) {
            if (model.ui.value.recordingSince != null) model.stopRecording() else requestMicrophone()
        }
        play = button("播放") { togglePlayback() }
        transcribe = button("重新转写") {
            if (model.ui.value.draft?.transcript?.isNotBlank() == true) {
                android.app.AlertDialog.Builder(this).setTitle("重新转写")
                    .setMessage("识别成功后会替换当前字幕。")
                    .setNegativeButton("取消", null).setPositiveButton("转写") { _, _ -> model.transcribe() }.show()
            } else {
                model.transcribe()
            }
        }
        editor.addView(actions(record, play, transcribe), vertical(4))
        seek = SeekBar(this).apply {
            contentDescription = "播放进度"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser && playerReady) player?.seekTo(value)
                    if (fromUser) updateTime()
                }
                override fun onStartTrackingTouch(view: SeekBar) { seeking = true }
                override fun onStopTrackingTouch(view: SeekBar) { seeking = false }
            })
        }
        editor.addView(seek)
        clock = label("", 13f).apply { gravity = Gravity.END }
        editor.addView(clock)

        editor.addView(label("照片字幕", 17f).apply { setTypeface(typeface, Typeface.BOLD) }, vertical(12))
        text = EditText(this).apply {
            hint = "录音后会自动转写，也可以手动输入"
            minLines = 2
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            setTextColor(INK)
            textSize = 16f
            filters = arrayOf(InputFilter.LengthFilter(250_000))
            doAfterTextChanged { if (!updatingText) model.editTranscript(it?.toString().orEmpty()) }
        }
        editor.addView(text, vertical(3))
        save = button("导出留声照片", true) { exportChoices() }
        editor.addView(save, vertical(11))
        return scroll
    }

    private fun render(state: EditorViewModel.State) {
        val draft = state.draft
        val audio = draft?.audio
        if (audio != playerFile) releasePlayer()
        preview.setPhoto(draft?.preview, draft?.transcript.orEmpty())
        name.text = draft?.name.orEmpty()
        name.isVisible = draft != null
        progress.isVisible = state.busy != null
        message.text = state.busy ?: state.message
        message.isVisible = message.text.isNotEmpty()
        editor.isVisible = draft != null
        val recording = state.recordingSince != null
        choose.isEnabled = state.idle
        capture.isEnabled = state.idle
        browse.isEnabled = state.idle
        record.isEnabled = state.idle || recording
        record.text = if (recording) "停止录音" else "开始录音"
        play.isEnabled = state.idle && audio != null
        transcribe.isEnabled = state.idle && audio != null
        text.isEnabled = state.idle
        save.isEnabled = state.idle && audio != null
        seek.max = (draft?.durationMs ?: 0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        seek.isVisible = audio != null && !recording
        seek.isEnabled = state.idle && playerReady
        clock.isVisible = audio != null || recording
        if (text.text.toString() != draft?.transcript.orEmpty()) {
            updatingText = true
            text.setText(draft?.transcript.orEmpty())
            text.setSelection(text.length())
            updatingText = false
        }
        if (state.staticCopy != null && staticCopyDialog == null) {
            staticCopyDialog = android.app.AlertDialog.Builder(this)
                .setTitle("生成静态照片")
                .setMessage("这张照片包含动态内容或附加图像。生成静态副本后可继续录音，副本只保留静态画面。")
                .setNegativeButton("取消") { _, _ -> model.resolveStaticCopy(false) }
                .setPositiveButton("生成副本") { _, _ -> model.resolveStaticCopy(true) }
                .setOnCancelListener { model.resolveStaticCopy(false) }
                .create().also { dialog ->
                    dialog.setOnDismissListener { staticCopyDialog = null }
                    dialog.show()
                }
        }
        updateTime()
    }

    private fun requestCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) launchCamera()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun launchCamera() = camera.launch(Intent(this, CameraActivity::class.java))

    private fun requestMicrophone() {
        releasePlayer()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) model.startRecording()
        else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun togglePlayback() {
        val file = model.ui.value.draft?.audio ?: return
        if (playerFile == file) {
            if (!playerReady) return
            player?.let { if (it.isPlaying) it.pause() else it.start() }
            updateTime()
            return
        }
        releasePlayer()
        try {
            val audio = MediaPlayer()
            player = audio
            playerFile = file
            audio.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            audio.setDataSource(file.absolutePath)
            audio.setOnPreparedListener {
                if (player === it) {
                    playerReady = true
                    if (foreground && model.ui.value.idle) it.start()
                    updateTime()
                }
            }
            audio.setOnCompletionListener {
                it.seekTo(0)
                updateTime()
            }
            audio.setOnErrorListener { _, _, _ ->
                releasePlayer()
                model.message("录音无法播放")
                true
            }
            audio.prepareAsync()
        } catch (_: Exception) {
            releasePlayer()
            model.message("录音无法播放")
        }
    }

    private fun updateTime() {
        val state = model.ui.value
        val recordingSince = state.recordingSince
        val position = if (playerReady) player?.currentPosition ?: 0 else 0
        if (!seeking && seek.progress != position) seek.progress = position
        seek.isEnabled = state.idle && playerReady
        clock.text = if (recordingSince != null) {
            time(SystemClock.elapsedRealtime() - recordingSince)
        } else {
            "${time((if (seeking) seek.progress else position).toLong())} / ${time(state.draft?.durationMs ?: 0)}"
        }
        play.text = if (playerReady && player?.isPlaying == true) "暂停" else "播放"
    }

    private fun releasePlayer() {
        player?.release()
        player = null
        playerFile = null
        playerReady = false
    }

    private fun exportChoices() {
        val draft = model.ui.value.draft ?: return
        val gallery = Build.VERSION.SDK_INT >= 29
        val options = if (gallery) arrayOf("保存到图库", "另存为文件", "分享原文件")
        else arrayOf("另存为文件", "分享原文件")
        android.app.AlertDialog.Builder(this)
            .setTitle("导出留声照片")
            .setItems(options) { _, which ->
                when (options[which]) {
                    "保存到图库" -> model.export(gallery = true)
                    "另存为文件" -> when (draft.format) {
                        PhotoFormat.JPEG -> jpegDocument.launch(draft.exportName())
                        PhotoFormat.PNG -> pngDocument.launch(draft.exportName())
                    }
                    else -> model.share()
                }
            }
            .show()
    }

    private fun share(event: EditorViewModel.Event.Share) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", event.file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = event.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(contentResolver, event.file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "分享留声照片"))
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        handler.post(tick)
    }

    override fun onPause() {
        foreground = false
        handler.removeCallbacks(tick)
        if (playerReady && player?.isPlaying == true) player?.pause()
        model.stopRecording()
        super.onPause()
    }

    override fun onDestroy() {
        staticCopyDialog?.setOnCancelListener(null)
        staticCopyDialog?.dismiss()
        releasePlayer()
        super.onDestroy()
    }

    private fun label(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(INK)
    }

    private fun button(title: String, primary: Boolean = false, click: (View) -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        textSize = 14f
        minHeight = dp(48)
        minimumWidth = 0
        setPadding(dp(2), dp(6), dp(2), dp(6))
        backgroundTintList = android.content.res.ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(Color.rgb(229, 232, 227), if (primary) ACCENT else Color.rgb(224, 236, 230)),
        )
        setTextColor(android.content.res.ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(Color.rgb(94, 102, 98), if (primary) Color.WHITE else INK),
        ))
        setOnClickListener(click)
    }

    private fun actions(vararg buttons: Button) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEachIndexed { index, button ->
            addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply { if (index > 0) marginStart = dp(5) })
        }
    }

    private fun vertical(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun time(ms: Long) = String.format(Locale.ROOT, "%02d:%02d", ms / 60_000, ms / 1000 % 60)

    private class PhotoPreview(context: android.content.Context) : FrameLayout(context) {
        private val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "照片预览"
        }
        private val empty = TextView(context).apply {
            text = "选择或拍摄一张照片"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(INK)
        }
        private val caption = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(8), context.dp(5), context.dp(8), context.dp(5))
            background = rounded(0xB6222925.toInt(), 10)
        }
        private var bitmap: Bitmap? = null

        init {
            clipToOutline = true
            addView(image, LayoutParams(-1, -1))
            addView(empty, LayoutParams(-1, -1))
            addView(caption, LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            caption.isVisible = false
        }

        fun setPhoto(value: Bitmap?, subtitle: String) {
            if (bitmap !== value) {
                bitmap = value
                image.setImageBitmap(value)
                reposition()
            }
            empty.isVisible = value == null
            image.isVisible = value != null
            caption.isVisible = value != null && subtitle.isNotBlank()
            caption.text = subtitle
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            reposition()
        }

        private fun reposition() {
            val photo = bitmap ?: return
            val scale = minOf(width.toFloat() / photo.width, height.toFloat() / photo.height)
            if (scale <= 0) return
            val photoWidth = (photo.width * scale).toInt()
            val photoHeight = (photo.height * scale).toInt()
            val margin = minOf(context.dp(12), photoWidth / 6)
            val topInset = minOf(context.dp(10), photoHeight / 8)
            caption.maxHeight = (photoHeight - 2 * topInset).coerceAtLeast(1)
            caption.layoutParams = LayoutParams((photoWidth - 2 * margin).coerceAtLeast(1), -2,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = (height - photoHeight) / 2 + topInset
            }
        }
    }

    companion object {
        private val PAPER = Color.rgb(247, 245, 239)
        private val INK = Color.rgb(31, 42, 36)
        private val ACCENT = Color.rgb(20, 90, 74)
    }
}

internal fun android.content.Context.dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

internal fun View.rounded(color: Int, radius: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = context.dp(radius).toFloat()
}
