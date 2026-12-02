package com.photophonograph.app.ui.viewer

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.text.InputFilter
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.textfield.TextInputEditText
import com.photophonograph.app.R
import com.photophonograph.app.audio.PhotoPlayer
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.TranscriptStatus
import com.photophonograph.app.ui.EditorViewModel
import com.photophonograph.app.ui.MainActivity
import com.photophonograph.app.ui.common.accentColor
import com.photophonograph.app.ui.common.accentContainer
import com.photophonograph.app.ui.common.actionButton
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.iconButton
import com.photophonograph.app.ui.common.inkColor
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.mutedColor
import com.photophonograph.app.ui.common.paperColor
import com.photophonograph.app.ui.common.rounded
import com.photophonograph.app.ui.common.showActions
import com.photophonograph.app.ui.common.viewerColor
import com.photophonograph.app.utils.audioTime
import com.photophonograph.app.utils.formatFileBytes
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PhotoViewerFragment : Fragment() {
    private val model: EditorViewModel by activityViewModels()
    private var selectedId: String? = null
    private var selected: LibraryPhoto? = null
    private var player: PhotoPlayer? = null
    private var playbackDrag: PlaybackDrag? = null
    private var pageCallback: ViewPager2.OnPageChangeCallback? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        ViewerView(requireContext())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = view as ViewerView
        val scope = viewLifecycleOwner.lifecycleScope
        val host = requireActivity() as MainActivity
        val adapter = PhotoPagerAdapter(model.library, scope)
        ui.pager.adapter = adapter
        val importOrder = requireArguments().getStringArray(IMPORT_ORDER).orEmpty()
        val importedIds = importOrder.toHashSet()
        selectedId = savedInstanceState?.getString(PHOTO_ID) ?: requireArguments().getString(PHOTO_ID)
        selected = null
        player = PhotoPlayer(model.library, scope, ::render, {
            playbackDrag = null
            render()
            model.message("录音无法播放")
        })
        var updatingPages = false
        var order = emptyList<String>()

        pageCallback = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (updatingPages) return
                val photo = adapter.currentList.getOrNull(position)
                val previousId = selected?.id
                if (previousId != null && previousId != photo?.id) adapter.resetZoom(previousId)
                select(photo)
            }
        }.also(ui.pager::registerOnPageChangeCallback)

        ui.back.setOnClickListener { findNavController().popBackStack() }
        ui.previous.setOnClickListener { ui.pager.setCurrentItem(ui.pager.currentItem - 1, true) }
        ui.next.setOnClickListener { ui.pager.setCurrentItem(ui.pager.currentItem + 1, true) }
        ui.captions.setOnClickListener { model.toggleCaptions() }
        ui.more.setOnClickListener { selected?.let { showPhotoActions(it, host) } }
        ui.record.setOnClickListener {
            val photo = selected ?: return@setOnClickListener
            if (model.recordingState.value?.since != null) model.stopRecording()
            else if (photo.hasAudio && model.confirmRecordingOverwrite) {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("覆盖现有录音？")
                    .setMessage("新录音保存成功后会覆盖原录音和字幕。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("开始录音") { _, _ -> beginRecording(host, photo.id) }
                    .show()
            } else beginRecording(host, photo.id)
        }
        ui.play.button.setOnClickListener { selected?.let { player?.toggle(it) } }
        ui.play.setDragListener(
            onStart = { startPlaybackDrag(it, ui.width / 2f) },
            onMove = { distance ->
                playbackDrag?.distance = distance
                updateTime(ui)
            },
            onEnd = { finishPlaybackDrag(it) },
        )

        scope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.photos.collect { photos ->
                    val byId = photos.associateBy { it.id }
                    if (order.isEmpty() && selectedId !in byId) return@collect
                    // Keep the swipe order stable while background work updates the album.
                    val existingOrder = importOrder.filter(byId::containsKey) +
                        order.filter { it in byId && it !in importedIds }
                    val existingIds = existingOrder.toHashSet()
                    order = existingOrder + photos.map { it.id }.filterNot(existingIds::contains)
                    val pages = order.mapNotNull(byId::get)
                    updatingPages = true
                    adapter.submitList(pages) {
                        val position = pages.indexOfFirst { it.id == selectedId }
                        if (position != -1) {
                            ui.pager.setCurrentItem(position, false)
                            select(pages[position])
                        } else if (selected != null && pages.isNotEmpty()) {
                            val replacement = ui.pager.currentItem.coerceIn(pages.indices)
                            ui.pager.setCurrentItem(replacement, false)
                            select(pages[replacement])
                        } else if (pages.isEmpty()) {
                            select(null)
                        }
                        updatingPages = false
                    }
                } }
                launch { model.recordingState.collect { render() } }
                launch { model.captionsVisible.collect { visible ->
                    updateCaptionButton(ui)
                    adapter.showCaptions(visible)
                } }
                launch { while (true) {
                    updateTime(ui)
                    delay(100)
                } }
            }
        }
        render()
    }

    private fun select(photo: LibraryPhoto?) {
        if (selected?.id != photo?.id || selected?.audioId != photo?.audioId) {
            player?.release()
            playbackDrag = null
        }
        selected = photo
        if (photo != null) selectedId = photo.id
        render()
    }

    private fun beginRecording(host: MainActivity, id: String) {
        playbackDrag = null
        player?.release()
        render()
        host.requestRecording(id)
    }

    private fun showPhotoActions(photo: LibraryPhoto, host: MainActivity) {
        val actions = buildList {
            add("文件详情" to { showFileDetails(photo.id) })
            add("编辑字幕" to { editCaption(photo) })
            if (photo.hasAudio) {
                add("重新转写" to { model.retryTranscription(photo.id) })
                add("导出留声照片" to { host.exportChoices(photo) })
            }
            add("从相册移除" to { confirmRemoval(photo) })
        }
        requireContext().showActions("照片操作", actions)
    }

    private fun showFileDetails(id: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val details = try {
                model.library.details(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                model.message("无法读取文件详情")
                return@launch
            }
            val context = requireContext()
            val photo = details.photo
            val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
            fun date(value: Long?) = value?.let { dateFormat.format(Date(it)) } ?: "未知"
            val fields = buildList {
                add("文件名\n" + photo.name)
                add("文件大小\n" + context.formatFileBytes(details.fileBytes))
                add("录音长度\n" + if (photo.hasAudio) audioTime(photo.durationMs) else "未录音")
                add("录音时间\n" + if (photo.hasAudio) date(photo.recordedAt) else "未录音")
                add("照片拍摄时间\n" + date(details.photoTakenAt))
                add("导入时间\n" + date(photo.createdAt))
                when (photo.transcriptStatus) {
                    TranscriptStatus.PENDING -> add("字幕\n等待或正在转写")
                    TranscriptStatus.FAILED -> add("字幕\n未识别字幕")
                    else -> Unit
                }
                photo.warning?.let { add(it) }
            }
            MaterialAlertDialogBuilder(context)
                .setTitle("文件详情")
                .setMessage(fields.joinToString("\n\n"))
                .setPositiveButton("关闭", null)
                .show()
        }
    }

    private fun editCaption(photo: LibraryPhoto) {
        val context = requireContext()
        val input = TextInputEditText(context).apply {
            minLines = 4
            maxLines = 10
            gravity = Gravity.TOP or Gravity.START
            hint = "输入照片字幕"
            filters = arrayOf(InputFilter.LengthFilter(20_000))
            setText(photo.transcript)
            setSelection(text?.length ?: 0)
        }
        val padded = FrameLayout(context).apply {
            setPadding(context.dp(22), context.dp(8), context.dp(22), 0)
            addView(input, FrameLayout.LayoutParams(-1, -2))
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("编辑字幕")
            .setView(padded)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ -> model.editTranscript(photo.id, input.text.toString().trim()) }
            .show()
    }

    private fun confirmRemoval(photo: LibraryPhoto) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("从应用内相册移除？")
            .setMessage("这张照片在应用内保存的录音和字幕也会一并移除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("移除") { _, _ ->
                model.remove(photo.id) { if (isResumed) findNavController().popBackStack() }
            }.show()
    }

    private fun render() {
        val ui = view as? ViewerView ?: return
        val photo = selected
        val recording = model.recordingState.value
        val active = recording?.photoId == photo?.id && recording != null
        val capturing = active && recording?.since != null
        val count = ui.pager.adapter?.itemCount ?: 0
        val position = ui.pager.currentItem
        ui.position.text = if (count > 0) (position + 1).toString() + " / " + count else ""
        ui.previous.isVisible = count > 1
        ui.next.isVisible = count > 1
        ui.previous.isEnabled = position > 0 && !capturing
        ui.next.isEnabled = position < count - 1 && !capturing
        ui.previous.alpha = if (ui.previous.isEnabled) 1f else 0.35f
        ui.next.alpha = if (ui.next.isEnabled) 1f else 0.35f
        ui.pager.isUserInputEnabled = !capturing
        ui.more.isEnabled = photo != null && !active
        updateCaptionButton(ui)
        ui.record.isVisible = photo != null
        ui.record.isEnabled = photo != null && (recording == null || capturing)
        ui.record.contentDescription = if (capturing) "停止录音" else "录音"
        ui.record.setImageResource(if (capturing) R.drawable.ic_stop else R.drawable.ic_mic)
        ui.record.backgroundTintList = ColorStateList.valueOf(if (capturing) 0xFFAD392A.toInt() else accentColor)
        ui.play.isVisible = photo?.hasAudio == true && !capturing
        ui.play.button.isEnabled = !active && player?.loading != true
        updateTime(ui)
    }

    private fun updateCaptionButton(ui: ViewerView) {
        val available = !selected?.transcript.isNullOrBlank()
        val checked = available && model.captionsVisible.value
        // MaterialButton only updates its checked state while enabled.
        if (available) ui.captions.isEnabled = true
        ui.captions.isChecked = checked
        ui.captions.isEnabled = available
        ViewCompat.setStateDescription(ui.captions, when {
            !available -> "暂无字幕"
            checked -> "已开启"
            else -> "已关闭"
        })
    }

    private fun startPlaybackDrag(direction: PlaybackDirection, horizontalSpan: Float) {
        val audio = player ?: return
        val photo = selected ?: return
        if (!photo.hasAudio || audio.loading || photo.durationMs <= 0) return
        val rate = model.seekSpeed
        val drag = PlaybackDrag(direction, audio.position.coerceIn(0, photo.durationMs), audio.playing, photo.durationMs,
            SystemClock.elapsedRealtime(), rate, horizontalSpan.coerceAtLeast(1f))
        playbackDrag = drag
        when (direction) {
            PlaybackDirection.FORWARD -> {
                drag.accelerating = audio.speedUp(rate)
                if (!drag.accelerating) audio.pause()
            }
            PlaybackDirection.REWIND -> audio.pause()
            PlaybackDirection.HORIZONTAL -> Unit
        }
    }

    private fun dragPosition(drag: PlaybackDrag, duration: Long, now: Long): Long = when {
        !drag.accelerating -> drag.preview(now)
        player?.playing == true -> player?.position?.coerceIn(drag.startPosition, duration) ?: drag.startPosition
        else -> duration
    }

    private fun finishPlaybackDrag(commit: Boolean, allowResume: Boolean = true) {
        val drag = playbackDrag ?: return
        val photo = selected ?: return
        val audio = player ?: return
        playbackDrag = null
        if (!commit && drag.direction == PlaybackDirection.HORIZONTAL) {
            render()
            return
        }
        val target = if (commit) dragPosition(drag, photo.durationMs, SystemClock.elapsedRealtime())
            else drag.startPosition
        val resume = allowResume && drag.wasPlaying && target < photo.durationMs
        audio.jump(photo, target, resume)
    }

    private fun updateTime(ui: ViewerView) {
        val now = SystemClock.elapsedRealtime()
        val recording = model.recordingState.value?.takeIf { it.photoId == selected?.id }
        ui.recordingTime.isVisible = recording != null
        if (recording != null) ui.recordingTime.text = recording.since?.let { audioTime(now - it) } ?: "保存中…"
        if (!ui.play.isVisible) {
            ui.play.progress = null
            return
        }
        val duration = selected?.durationMs ?: 0
        val drag = playbackDrag
        val position = drag?.let { dragPosition(it, duration, now) } ?: player?.position ?: 0
        val playing = player?.playing == true
        val label = when {
            playing -> "暂停 " + audioTime(position)
            drag != null -> "定位 " + audioTime(position)
            player?.loading == true -> "加载中…"
            else -> "播放 " + audioTime(duration)
        }
        if (ui.play.button.text != label) ui.play.button.text = label
        ui.play.progress = if (playing && duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(PHOTO_ID, selectedId)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        finishPlaybackDrag(commit = false, allowResume = false)
        player?.pause()
        model.stopRecording()
        super.onPause()
    }

    override fun onDestroyView() {
        val ui = view as? ViewerView
        pageCallback?.let { ui?.pager?.unregisterOnPageChangeCallback(it) }
        ui?.pager?.adapter = null
        pageCallback = null
        playbackDrag = null
        player?.release()
        player = null
        super.onDestroyView()
    }

    companion object {
        internal const val PHOTO_ID = "photoId"
        internal const val IMPORT_ORDER = "importOrder"
    }
}

internal class ViewerView(context: Context) : FrameLayout(context) {
    private val target = context.dp(48)
    private val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val pager = ViewPager2(context).apply {
        id = R.id.photo_pager
        isSaveEnabled = false
        setBackgroundColor(viewerColor)
    }
    val back = context.iconButton(R.drawable.ic_back, "返回相册", inkColor, Color.TRANSPARENT) {}
    val previous = context.iconButton(R.drawable.ic_previous, "上一张照片", inkColor, Color.TRANSPARENT) {}.apply {
        id = R.id.previous_photo
    }
    val next = context.iconButton(R.drawable.ic_next, "下一张照片", inkColor, Color.TRANSPARENT) {}.apply {
        id = R.id.next_photo
    }
    val more = context.iconButton(R.drawable.ic_more, "更多照片操作", inkColor, Color.TRANSPARENT) {}.apply {
        id = R.id.photo_more
    }
    val captions = context.actionButton("字幕") {}.apply {
        id = R.id.caption_toggle
        isCheckable = true
        backgroundTintList = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Color.TRANSPARENT, accentContainer, Color.TRANSPARENT),
        )
    }
    val position = context.label("", 13f, mutedColor).apply { gravity = Gravity.CENTER }
    val recordingTime = context.label("", 12f, Color.WHITE).apply {
        background = context.rounded(0xD9212F2A.toInt(), 16)
        setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val record = FloatingActionButton(context).apply {
        id = R.id.record_photo
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        size = FloatingActionButton.SIZE_NORMAL
    }
    val play = FloatingPlayback(context)

    init {
        setBackgroundColor(paperColor)
        addView(LinearLayout(context).apply {
            if (landscape) {
                orientation = LinearLayout.HORIZONTAL
                addView(sideControls(), LinearLayout.LayoutParams(context.dp(144), -1))
                addView(pager, LinearLayout.LayoutParams(0, -1, 1f))
            } else {
                orientation = LinearLayout.VERTICAL
                addView(toolbar(), LinearLayout.LayoutParams(-1, -2))
                addView(pager, LinearLayout.LayoutParams(-1, 0, 1f))
            }
        }, LayoutParams(-1, -1))
        addView(play, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = context.dp(12)
        })
        addView(record, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = context.dp(16)
            marginEnd = context.dp(16)
        })
        addView(recordingTime, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = context.dp(82)
            marginEnd = context.dp(16)
        })
    }

    private fun toolbar() = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(4), context.dp(3), context.dp(4), context.dp(3))
        addView(back, LinearLayout.LayoutParams(target, target))
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        addView(pagination(), LinearLayout.LayoutParams(-2, -2))
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        addView(captions, LinearLayout.LayoutParams(-2, target))
        addView(more, LinearLayout.LayoutParams(target, target))
    }

    private fun sideControls() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, context.dp(4), 0, 0)
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER
            addView(back, LinearLayout.LayoutParams(target, target))
            addView(more, LinearLayout.LayoutParams(target, target))
        }, LinearLayout.LayoutParams(-1, target))
        addView(captions, LinearLayout.LayoutParams(-2, target))
        addView(pagination(), LinearLayout.LayoutParams(-1, target))
    }

    private fun pagination() = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        addView(previous, LinearLayout.LayoutParams(target, target))
        addView(position, LinearLayout.LayoutParams(-2, -2))
        addView(next, LinearLayout.LayoutParams(target, target))
    }
}
