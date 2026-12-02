package com.photophonograph.app

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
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
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PhotoViewerFragment : Fragment() {
    private val model: EditorViewModel by activityViewModels()
    private var selectedId: String? = null
    private var selected: LibraryPhoto? = null
    private var player: PhotoPlayer? = null
    private var seeking = false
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
        player = PhotoPlayer(model.library, scope, ::render, { model.message("录音无法播放") })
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
        ui.play.setOnClickListener { selected?.let { player?.toggle(it) } }
        ui.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    if (!seeking) player?.seek(progress)
                    updateTime(ui)
                }
            }
            override fun onStartTrackingTouch(bar: SeekBar) { seeking = true }
            override fun onStopTrackingTouch(bar: SeekBar) {
                seeking = false
                player?.seek(bar.progress)
            }
        })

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
                    delay(250)
                } }
            }
        }
        render()
    }

    private fun select(photo: LibraryPhoto?) {
        if (selected?.id != photo?.id || selected?.audioId != photo?.audioId) {
            player?.release()
            seeking = false
        }
        selected = photo
        if (photo != null) selectedId = photo.id
        render()
    }

    private fun beginRecording(host: MainActivity, id: String) {
        player?.release()
        render()
        host.requestRecording(id)
    }

    private fun showPhotoActions(photo: LibraryPhoto, host: MainActivity) {
        val actions = buildList {
            add("编辑字幕" to { editCaption(photo) })
            if (photo.hasAudio) {
                add("重新转写" to { model.retryTranscription(photo.id) })
                add("导出留声照片" to { host.exportChoices(photo) })
            }
            add("从相册移除" to { confirmRemoval(photo) })
        }
        requireContext().showActions("照片操作", actions)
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
        ui.title.text = photo?.name.orEmpty()
        ui.status.text = when {
            capturing -> "录音中"
            active -> "正在保存录音"
            photo?.hasAudio != true -> photo?.warning ?: "未录音"
            photo.transcriptStatus == TranscriptStatus.PENDING -> "录音已保存 · 等待或正在转写"
            photo.transcriptStatus == TranscriptStatus.FAILED -> "录音已保存 · 未识别字幕"
            else -> "录音已保存"
        }
        ui.record.isEnabled = photo != null && (recording == null || capturing)
        ui.record.text = if (capturing) "停止录音" else "录音"
        ui.record.setIconResource(if (capturing) R.drawable.ic_stop else R.drawable.ic_mic)
        ui.record.backgroundTintList = ColorStateList.valueOf(if (capturing) 0xFFAD392A.toInt() else accentColor)
        ui.play.isVisible = photo?.hasAudio == true && !capturing
        ui.play.isEnabled = !active && player?.loading != true
        ui.seek.isVisible = ui.play.isVisible
        ui.seek.max = (photo?.durationMs ?: 0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        ui.seek.isEnabled = !active && player?.ready == true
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

    private fun updateTime(ui: ViewerView) {
        val since = model.recordingState.value?.takeIf { it.photoId == selected?.id }?.since
        val now = player?.position ?: 0
        if (!seeking && ui.seek.progress != now) ui.seek.progress = now
        ui.time.isVisible = since != null || selected?.hasAudio == true
        ui.time.text = if (since != null) audioTime(SystemClock.elapsedRealtime() - since)
            else audioTime((if (seeking) ui.seek.progress else now).toLong()) + " / " +
                audioTime(selected?.durationMs ?: 0)
        ui.play.text = when {
            player?.playing == true -> "暂停"
            player?.loading == true -> "加载中"
            else -> "播放"
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(PHOTO_ID, selectedId)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        player?.pause()
        model.stopRecording()
        super.onPause()
    }

    override fun onDestroyView() {
        val ui = view as? ViewerView
        pageCallback?.let { ui?.pager?.unregisterOnPageChangeCallback(it) }
        ui?.pager?.adapter = null
        pageCallback = null
        player?.release()
        player = null
        super.onDestroyView()
    }

    companion object {
        internal const val PHOTO_ID = "photoId"
        internal const val IMPORT_ORDER = "importOrder"
    }
}

private class ViewerView(context: Context) : LinearLayout(context) {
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
    val more = context.iconButton(R.drawable.ic_more, "照片操作", inkColor, Color.TRANSPARENT) {}
    val captions = context.actionButton("字幕") {}.apply {
        id = R.id.caption_toggle
        isCheckable = true
        backgroundTintList = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Color.TRANSPARENT, accentContainer, Color.TRANSPARENT),
        )
    }
    val position = context.label("", 13f, mutedColor).apply { gravity = Gravity.CENTER }
    val title = context.label("", 14f, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    val status = context.label("", 12f, mutedColor).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val seek = SeekBar(context).apply {
        contentDescription = "播放进度"
        progressTintList = ColorStateList.valueOf(accentColor)
        thumbTintList = ColorStateList.valueOf(accentColor)
    }
    val time = context.label("", 12f, mutedColor).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        setTypeface(android.graphics.Typeface.MONOSPACE)
    }
    val record = ExtendedFloatingActionButton(context).apply {
        setTextColor(Color.WHITE)
        setIconTint(ColorStateList.valueOf(Color.WHITE))
    }
    val play = context.actionButton("播放") {}

    init {
        setBackgroundColor(paperColor)
        if (landscape) {
            orientation = HORIZONTAL
            val paneWidth = (resources.configuration.screenWidthDp / 3).coerceIn(214, 288)
            val controls = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(toolbar(), LayoutParams(-1, -2))
                addView(ScrollView(context).apply {
                    addView(metadata(paneWidth), FrameLayout.LayoutParams(-1, -2))
                }, LayoutParams(-1, 0, 1f))
            }
            addView(controls, LayoutParams(context.dp(paneWidth), -1))
            addView(pager, LayoutParams(0, -1, 1f))
        } else {
            orientation = VERTICAL
            addView(toolbar(), LayoutParams(-1, -2))
            addView(pager, LayoutParams(-1, 0, 1f))
            addView(metadata(), LayoutParams(-1, -2))
        }
    }

    private fun toolbar() = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(4), context.dp(3), context.dp(4), context.dp(3))
        addView(back, LayoutParams(target, target))
        addView(View(context), LayoutParams(0, 1, 1f))
        if (!landscape) {
            addView(pagination(), LayoutParams(-2, -2))
            addView(View(context), LayoutParams(0, 1, 1f))
        }
        addView(captions, LayoutParams(-2, target))
        addView(more, LayoutParams(target, target))
    }

    private fun pagination() = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        addView(previous, LayoutParams(target, target))
        addView(position, LayoutParams(-2, -2))
        addView(next, LayoutParams(target, target))
    }

    private fun metadata(paneWidth: Int = 0): LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(16), context.dp(9), context.dp(16), context.dp(9))
        if (landscape) title.maxLines = 2
        addView(title)
        addView(status)
        if (landscape) {
            addView(pagination(), LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        }
        val progress = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            if (landscape) {
                orientation = VERTICAL
                addView(seek, LayoutParams(-1, context.dp(32)))
                addView(time, LayoutParams(-1, -2))
            } else {
                addView(seek, LayoutParams(0, context.dp(32), 1f))
                addView(time, LayoutParams(-2, -2))
            }
        }
        addView(progress, LayoutParams(-1, -2))
        addView(playbackActions(paneWidth), LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
    }

    private fun playbackActions(paneWidth: Int) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        if (landscape && (paneWidth < 248 || resources.configuration.fontScale > 1.2f)) {
            orientation = VERTICAL
            addView(play, LayoutParams(-1, target).apply { bottomMargin = context.dp(8) })
            addView(record, LayoutParams(-1, -2))
        } else {
            addView(play, LayoutParams(-2, target))
            addView(View(context), LayoutParams(0, 1, 1f))
            addView(record, LayoutParams(-2, -2))
        }
    }
}
