package com.photophonograph.app.ui.viewer

import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.transition.Fade
import android.view.animation.AnimationUtils
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.core.app.SharedElementCallback
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.textfield.TextInputEditText
import com.photophonograph.app.R
import com.photophonograph.app.audio.PhotoPlayer
import com.photophonograph.app.data.library.AudioTrack
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.TranscriptStatus
import com.photophonograph.app.data.library.nextTrackNumber
import com.photophonograph.app.ui.EditorViewModel
import com.photophonograph.app.ui.MainActivity
import com.photophonograph.app.ui.common.accentColor
import com.photophonograph.app.ui.common.accentContainer
import com.photophonograph.app.ui.common.actionButton
import com.photophonograph.app.ui.common.chooseTrack
import com.photophonograph.app.ui.common.displayName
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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal class ViewerPlaybackState : ViewModel() {
    data class Entry(val photoId: String, val trackId: String, val state: PhotoPlayer.State)

    var pending: Entry? = null
}

class PhotoViewerFragment : Fragment() {

    private val model: EditorViewModel by activityViewModels()
    private val retainedPlayback: ViewerPlaybackState by viewModels()
    private var pausedPlayback: ViewerPlaybackState.Entry? = null
    private var selectedId: String? = null
    private var selected: LibraryPhoto? = null
    private var player: PhotoPlayer? = null
    private var fastForward: FastForward? = null
    private var pageCallback: ViewPager2.OnPageChangeCallback? = null
    private var activeTrackId: String? = null
    private var selectedCaptionTrackId: String? = null

    // A dialog choice lasts for this playback. A tapped caption stays selected for replay.
    private val playbackTargetId get() = selectedCaptionTrackId ?: activeTrackId.takeUnless { player?.atEnd == true }

    private var captionEdit: CaptionEditor? = null
    private var closeCaptionOnBack: OnBackPressedCallback? = null
    private var captionSelection: PopupWindow? = null

    private val hasSharedPhoto get() = requireArguments().getBoolean(SHARED_PHOTO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (hasSharedPhoto) {
            sharedElementEnterTransition = PhotoTransition().apply {
                duration = 320
                interpolator = AnimationUtils.loadInterpolator(requireContext(), android.R.interpolator.fast_out_slow_in)
            }
            enterTransition = Fade(Fade.IN).apply { duration = 320 }
            returnTransition = Fade(Fade.OUT).apply { duration = 200 }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        ViewerView(requireContext())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = view as ViewerView
        val scope = viewLifecycleOwner.lifecycleScope
        val host = requireActivity() as MainActivity
        val adapter = PhotoPagerAdapter(model.library, scope, model.captionVisibility.value,
            model::hiddenCaptionNumbers, ::beginCaptionEdit, ::selectCaptionTrack, captionsRevealed = savedInstanceState != null)
        var leaving = false
        fun revealAfterTransition(duration: Long) {
            ui.doOnPreDraw {
                scope.launch {
                    delay(duration)
                    while (!leaving && selectedId?.let(adapter::transitionPhoto) == null) delay(16)
                    if (!leaving) adapter.revealCaptions(true)
                }
            }
        }
        ui.pager.adapter = adapter
        (ui.pager.getChildAt(0) as? RecyclerView)?.itemAnimator = null
        val importOrder = requireArguments().getStringArray(IMPORT_ORDER).orEmpty()
        val importedIds = importOrder.toHashSet()
        selectedId = savedInstanceState?.getString(PHOTO_ID) ?: requireArguments().getString(PHOTO_ID)
        selected = null
        activeTrackId = savedInstanceState?.getString(ACTIVE_TRACK_ID)
        selectedCaptionTrackId = savedInstanceState?.getString(SELECTED_CAPTION_TRACK_ID)
        if (hasSharedPhoto) {
            setEnterSharedElementCallback(object : SharedElementCallback() {
                override fun onMapSharedElements(names: List<String>, sharedElements: MutableMap<String, View>) {
                    val name = names.firstOrNull() ?: return
                    val image = selectedId?.let(adapter::transitionPhoto)
                    if (image == null) sharedElements.remove(name) else sharedElements[name] = image
                }
            })
            if (savedInstanceState == null) {
                postponeEnterTransition(350, TimeUnit.MILLISECONDS)
                scope.launch {
                    withTimeoutOrNull(300) {
                        while (selectedId?.let(adapter::transitionPhoto) == null) delay(16)
                    }
                    startPostponedEnterTransition()
                    revealAfterTransition(320)
                }
            }
        } else if (savedInstanceState == null) {
            revealAfterTransition(200)
        }
        player = PhotoPlayer(model.library, scope, ::render) {
            fastForward = null
            render()
            model.message(getString(R.string.audio_playback_failed))
        }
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

        fun leaveViewer() {
            leaving = true
            adapter.revealCaptions(false)
            findNavController().popBackStack()
        }
        ui.back.setOnClickListener { leaveViewer() }
        host.onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leaveViewer()
        })
        ui.previous.setOnClickListener { ui.pager.setCurrentItem(ui.pager.currentItem - 1, true) }
        ui.next.setOnClickListener { ui.pager.setCurrentItem(ui.pager.currentItem + 1, true) }
        ui.captions.setOnClickListener { selected?.let { model.toggleCaptions(it.id) } }
        ui.captions.setOnLongClickListener {
            val photo = selected ?: return@setOnLongClickListener false
            showCaptionSelection(photo, ui, adapter)
        }
        ui.undoCaption.setOnClickListener { captionEdit?.undo() }
        ui.redoCaption.setOnClickListener { captionEdit?.redo() }
        ui.cancelCaptionEdit.setOnClickListener { finishCaptionEdit(save = false) }
        ui.saveCaptionEdit.setOnClickListener { finishCaptionEdit(save = true) }
        closeCaptionOnBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = finishCaptionEdit(save = false)
        }.also { host.onBackPressedDispatcher.addCallback(viewLifecycleOwner, it) }
        ui.more.setOnClickListener { selected?.let { showPhotoActions(it, host) } }
        ui.record.setOnClickListener {
            val photo = selected ?: return@setOnClickListener
            if (model.recordingState.value?.since != null) model.stopRecording()
            else chooseRecording(host, photo)
        }
        ui.play.button.setOnClickListener {
            val photo = selected ?: return@setOnClickListener
            val track = photo.tracks.firstOrNull { it.id == playbackTargetId }
            if (track != null) playTrack(photo, track)
            else requireContext().chooseTrack(getString(R.string.select_playback_track), photo.tracks) { playTrack(photo, it) }
        }
        ui.play.setFastForwardListener(::startFastForward) { finishFastForward(commit = it) }
        ui.play.setSeekListener { fraction ->
            val photo = selected ?: return@setSeekListener
            val track = currentTrack(photo) ?: return@setSeekListener
            val audio = player ?: return@setSeekListener
            if (audio.hasStarted && !audio.atEnd && !audio.loading && fastForward == null) {
                val target = (track.durationMs * fraction.toDouble()).roundToLong()
                audio.jump(photo.id, track.id, target, play = target < track.durationMs)
            }
        }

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
                launch { model.captionVisibility.collect { visibility ->
                    if (!visibility.forPhoto(selected?.id)) finishCaptionEdit(save = false)
                    updateCaptionButton(ui)
                    adapter.showCaptions(visibility)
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
        if (selected?.id != photo?.id) captionSelection?.dismiss()
        if (photo?.id != selectedId || (activeTrackId != null && photo?.tracks.orEmpty().none { it.id == activeTrackId })) {
            activeTrackId = null
            selectedCaptionTrackId = null
            player?.release()
            fastForward = null
        }
        if (selectedCaptionTrackId != null && photo?.hasCaption(selectedCaptionTrackId) != true) {
            selectedCaptionTrackId = null
        }
        selected = photo
        if (photo != null) selectedId = photo.id
        if (hasSharedPhoto) (activity as? MainActivity)?.returningPhotoId = photo?.id
        if (photo != null) {
            val entry = retainedPlayback.pending
            retainedPlayback.pending = null
            if (entry?.photoId == photo.id && activeTrackId == entry.trackId) {
                player?.restore(entry.photoId, entry.trackId, entry.state)
            }
        }
        captionEdit?.let {
            if (photo == null || it.photoId != photo.id || !it.isValidFor(photo)) {
                finishCaptionEdit(save = false)
            }
        }
        render()
    }

    private fun currentTrack(photo: LibraryPhoto?): AudioTrack? {
        val tracks = photo?.tracks.orEmpty()
        return tracks.firstOrNull { it.id == activeTrackId } ?: tracks.firstOrNull()
    }

    private fun LibraryPhoto.hasCaption(trackId: String?) = if (trackId == null) {
        !hasAudio && standaloneCaption.text.isNotBlank()
    } else {
        tracks.any { it.id == trackId && it.caption.text.isNotBlank() }
    }

    private fun selectCaptionTrack(photoId: String, trackId: String?) {
        val photo = selected?.takeIf { it.id == photoId } ?: return
        if (captionEdit != null || model.recordingState.value != null) return
        if (trackId != null && !photo.hasCaption(trackId)) return
        selectedCaptionTrackId = trackId
        // Clearing the outline while listening should not interrupt the audio.
        if (trackId == activeTrackId || (trackId == null && player?.playing == true)) render()
        else activateTrack(trackId)
    }

    private fun playTrack(photo: LibraryPhoto, track: AudioTrack) {
        val current = selected?.takeIf { it.id == photo.id } ?: return
        if (current.tracks.none { it.id == track.id } || model.recordingState.value != null) return
        activateTrack(track.id)
        player?.toggle(photo.id, track.id)
    }

    private fun activateTrack(trackId: String?) {
        if (activeTrackId == trackId) return
        player?.release()
        fastForward = null
        activeTrackId = trackId
        render()
    }

    private fun chooseRecording(host: MainActivity, photo: LibraryPhoto) {
        val tracks = photo.tracks
        if (tracks.isEmpty()) {
            beginRecording(host, photo.id, null)
            return
        }
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.record_again))
            .setNegativeButton(getString(R.string.cancel), null)
        val overwrite = {
            requireContext().chooseTrack(getString(R.string.select_overwrite_track), tracks) { beginRecording(host, photo.id, it.id) }
        }
        if (tracks.nextTrackNumber() != null) {
            dialog.setNeutralButton(getString(R.string.overwrite_track)) { _, _ -> overwrite() }
            dialog.setPositiveButton(getString(R.string.new_track)) { _, _ -> beginRecording(host, photo.id, null) }
        } else {
            dialog.setMessage(getString(R.string.track_limit_reached))
            dialog.setPositiveButton(getString(R.string.overwrite_track)) { _, _ -> overwrite() }
        }
        dialog.show()
    }

    private fun showCaptionSelection(photo: LibraryPhoto, anchor: View, adapter: PhotoPagerAdapter): Boolean {
        val tracks = photo.tracks
        val choices = if (tracks.isEmpty()) {
            val caption = photo.standaloneCaption
            if (caption.text.isBlank()) return false
            listOf(STANDALONE_CAPTION_NUMBER to caption.title.ifBlank { getString(R.string.photo_caption) })
        } else {
            tracks.filter { it.caption.text.isNotBlank() }.map { it.number to it.displayName(requireContext()) }
        }
        if (choices.isEmpty()) return false
        if (captionSelection != null) return true
        val context = anchor.context
        var hidden = model.hiddenCaptionNumbers(photo.id)
        val rowHeight = context.dp(48)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            choices.forEach { (number, label) ->
                val item = MaterialCheckBox(context).apply {
                    text = label
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    isChecked = number !in hidden
                    setOnCheckedChangeListener { _, selected ->
                        hidden = if (selected) hidden - number else hidden + number
                        adapter.previewCaptions(photo.id, hidden)
                    }
                }
                addView(item, LinearLayout.LayoutParams(-1, rowHeight))
            }
        }
        val popup = PopupWindow(context).apply {
            width = minOf(context.dp(328), (anchor.width - context.dp(24)).coerceAtLeast(1))
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            isFocusable = true
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            setBackgroundDrawable(context.rounded(paperColor, 18))
            elevation = context.dp(8).toFloat()
            setOnDismissListener {
                captionSelection = null
                adapter.previewCaptions(photo.id, null)
            }
        }
        popup.contentView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(8))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                val title = context.label(getString(R.string.select_visible_captions), 16f, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                addView(title, LinearLayout.LayoutParams(0, -2, 1f))
                addView(context.actionButton(getString(R.string.done)) {
                    model.saveCaptionSelection(photo.id, hidden)
                    popup.dismiss()
                }, LinearLayout.LayoutParams(-2, rowHeight))
            }, LinearLayout.LayoutParams(-1, -2))
            val maxListHeight = (anchor.height / 2 - context.dp(60)).coerceAtLeast(rowHeight)
            addView(ScrollView(context).apply { addView(list) },
                LinearLayout.LayoutParams(-1, minOf(rowHeight * choices.size, maxListHeight)))
        }
        captionSelection = popup
        popup.showAtLocation(anchor, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, context.dp(12))
        adapter.previewCaptions(photo.id, hidden)
        return true
    }

    private fun beginRecording(host: MainActivity, id: String, overwriteId: String?) {
        if (selected?.id != id || model.recordingState.value != null) return
        fastForward = null
        player?.release()
        render()
        host.requestRecording(id, overwriteId)
    }

    private fun beginCaptionEdit(photoId: String, trackId: String?, page: PhotoPageView) {
        selected?.takeIf { it.id == photoId && it.hasCaption(trackId) } ?: return
        if (captionEdit != null || model.recordingState.value != null) return
        val ui = view as? ViewerView ?: return
        captionEdit = page.beginEdit(photoId, trackId, ui::showCaptionHistory) ?: return
        finishFastForward(commit = false, allowResume = false)
        player?.pause()
        render()
    }

    private fun finishCaptionEdit(save: Boolean) {
        val edit = captionEdit ?: return
        captionEdit = null
        val changes = edit.finish()
        if (save && changes.isNotEmpty()) model.saveCaptionEdits(edit.photoId, changes)
        render()
    }

    private fun showPhotoActions(photo: LibraryPhoto, host: MainActivity) {
        val captionTracks = photo.tracks.filter { it.caption.text.isNotBlank() }
        val actions = buildList {
            add(getString(R.string.file_details) to { showFileDetails(photo.id) })
            if (captionTracks.isNotEmpty() || photo.hasCaption(null)) {
                add(getString(R.string.edit_captions) to {
                    if (photo.hasAudio) {
                        requireContext().chooseTrack(getString(R.string.select_edit_caption_track), captionTracks) { editCaption(photo, it) }
                    } else editCaption(photo, null)
                })
            }
            if (photo.hasAudio) {
                add(getString(R.string.export_phonograph_photo) to { host.exportChoices(photo) })
            }
            add(getString(R.string.share_options) to { host.shareChoices(listOf(photo)) })
            if (photo.hasAudio) {
                add(getString(R.string.delete_recording_and_captions) to {
                    requireContext().chooseTrack(getString(R.string.select_delete_recording_track), photo.tracks) {
                        confirmRecordingDeletion(photo.id, it)
                    }
                })
            }
            add(getString(R.string.remove_from_album) to { confirmRemoval(photo) })
        }
        requireContext().showActions(getString(R.string.photo_actions), actions)
    }

    private fun showFileDetails(id: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val details = try {
                model.library.details(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                model.message(getString(R.string.read_file_details_failed))
                return@launch
            }
            val context = requireContext()
            val photo = details.photo
            val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
            fun date(value: Long?) = value?.let { dateFormat.format(Date(it)) } ?: getString(R.string.unknown)
            fun status(track: AudioTrack) = when (track.status) {
                TranscriptStatus.PENDING -> getString(R.string.transcription_waiting)
                TranscriptStatus.FAILED -> getString(R.string.transcription_unrecognized)
                else -> null
            }
            val fields = buildList {
                add(getString(R.string.detail_filename, photo.name))
                add(getString(R.string.detail_file_size, context.formatFileBytes(details.fileBytes)))
                val tracks = photo.tracks
                if (tracks.size <= 1) {
                    val track = tracks.singleOrNull()
                    add(getString(R.string.detail_audio_duration, track?.let { audioTime(it.durationMs) } ?: getString(R.string.not_recorded)))
                    add(getString(R.string.detail_recording_time, track?.let { date(it.recordedAt) } ?: getString(R.string.not_recorded)))
                    track?.let(::status)?.let { add(getString(R.string.detail_captions, it)) }
                } else {
                    for (track in tracks) {
                        val title = track.caption.title.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                        val state = status(track)?.let { "\n$it" }.orEmpty()
                        add(getString(R.string.detail_track, track.number, title, audioTime(track.durationMs), date(track.recordedAt), state))
                    }
                }
                add(getString(R.string.detail_taken_at, date(details.photoTakenAt)))
                add(getString(R.string.detail_imported_at, date(photo.createdAt)))
                photo.warning?.let { add(it) }
            }
            MaterialAlertDialogBuilder(context)
                .setTitle(getString(R.string.file_details))
                .setMessage(fields.joinToString("\n\n"))
                .setPositiveButton(getString(R.string.close), null)
                .show()
        }
    }

    private fun editCaption(photo: LibraryPhoto, track: AudioTrack?) {
        val context = requireContext()
        val caption = track?.caption ?: photo.standaloneCaption
        val title = TextInputEditText(context).apply {
            hint = getString(R.string.caption_title_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(120))
            setText(caption.title)
        }
        val input = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
            maxLines = 10
            gravity = Gravity.TOP or Gravity.START
            hint = getString(R.string.caption_text_hint)
            filters = arrayOf(InputFilter.LengthFilter(20_000))
            setText(caption.text)
            setSelection(text?.length ?: 0)
        }
        val padded = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(22), context.dp(8), context.dp(22), 0)
            addView(title, LinearLayout.LayoutParams(-1, -2))
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        val initialText = input.text.toString()
        val initialTitle = title.text.toString()
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(getString(R.string.edit_captions))
            .setView(padded)
            .setNegativeButton(getString(R.string.cancel), null)
            .setPositiveButton(getString(R.string.save)) { _, _ ->
                val editedText = input.text.toString().takeUnless { it == initialText }?.trim()
                val editedTitle = title.text.toString().takeUnless { it == initialTitle }?.trim() ?: caption.title
                model.editTranscript(photo.id, track?.id, editedText, editedTitle)
            }
            .apply { if (track != null) setNeutralButton(R.string.retry_transcription, null) }
            .show()
        if (track != null) {
            fun retranscribe() {
                dialog.dismiss()
                model.retryTranscription(photo.id, track.id)
            }
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                if (input.text.toString() == initialText && title.text.toString() == initialTitle) {
                    retranscribe()
                } else {
                    MaterialAlertDialogBuilder(context)
                        .setTitle(R.string.retry_transcription)
                        .setMessage(R.string.retry_transcription_discard_edits)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.retry_transcription) { _, _ -> retranscribe() }
                        .show()
                }
            }
        }
    }

    private fun confirmRecordingDeletion(photoId: String, track: AudioTrack) {
        val context = requireContext()
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.delete_recording_confirmation)
            .setMessage(getString(R.string.delete_recording_explanation, track.displayName(context)))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> model.deleteRecording(photoId, track.id) }
            .show()
    }

    private fun confirmRemoval(photo: LibraryPhoto) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.remove_from_internal_album))
            .setMessage(getString(R.string.remove_single_explanation))
            .setNegativeButton(getString(R.string.cancel), null)
            .setPositiveButton(getString(R.string.remove)) { _, _ ->
                model.remove(photo.id) { if (isResumed) findNavController().popBackStack() }
            }.show()
    }

    private fun render() {
        val ui = view as? ViewerView ?: return
        val photo = selected
        val recording = model.recordingState.value
        val active = recording?.photoId == photo?.id && recording != null
        val capturing = active && recording?.since != null
        val editing = captionEdit != null
        (ui.pager.adapter as? PhotoPagerAdapter)?.showPlaybackTrack(photo?.id, selectedCaptionTrackId)
        ui.showCaptionControls(editing)
        closeCaptionOnBack?.isEnabled = editing
        val count = ui.pager.adapter?.itemCount ?: 0
        val position = ui.pager.currentItem
        ui.position.text = if (count > 0) getString(R.string.photo_album_position, position + 1, count) else ""
        ui.previous.isVisible = count > 1
        ui.next.isVisible = count > 1
        ui.previous.isEnabled = position > 0 && !capturing
        ui.next.isEnabled = position < count - 1 && !capturing
        ui.previous.alpha = if (ui.previous.isEnabled) 1f else 0.35f
        ui.next.alpha = if (ui.next.isEnabled) 1f else 0.35f
        ui.pager.isUserInputEnabled = !capturing && !editing
        ui.more.isEnabled = photo != null && !active
        updateCaptionButton(ui)
        ui.record.isVisible = photo != null && !editing
        ui.record.isEnabled = photo != null && (recording == null || capturing)
        ui.record.contentDescription = if (capturing) getString(R.string.stop_recording) else getString(R.string.record)
        ui.record.setImageResource(if (capturing) R.drawable.ic_stop else R.drawable.ic_mic)
        ui.record.backgroundTintList = ColorStateList.valueOf(if (capturing) 0xFFAD392A.toInt() else accentColor)
        ui.play.isVisible = photo?.hasAudio == true && !capturing && !editing
        ui.play.button.isEnabled = !active && player?.loading != true
        updateTime(ui)
    }

    private fun updateCaptionButton(ui: ViewerView) {
        val available = selected?.let { photo ->
            if (photo.hasAudio) photo.tracks.any { it.caption.text.isNotBlank() }
            else photo.standaloneCaption.text.isNotBlank()
        } == true
        val checked = available && model.captionVisibility.value.forPhoto(selected?.id)
        // MaterialButton only updates its checked state while enabled.
        if (available) ui.captions.isEnabled = true
        ui.captions.isChecked = checked
        ui.captions.isEnabled = available
        ViewCompat.setStateDescription(ui.captions, when {
            !available -> getString(R.string.captions_unavailable)
            checked -> getString(R.string.enabled)
            else -> getString(R.string.disabled)
        })
    }

    private fun startFastForward(): Boolean {
        val audio = player ?: return false
        val photo = selected ?: return false
        val track = currentTrack(photo) ?: return false
        if (audio.loading || track.durationMs <= 0 || (photo.tracks.size > 1 && activeTrackId == null)) return false
        activateTrack(track.id)
        val start = audio.position.coerceIn(0, track.durationMs)
        if (audio.atEnd || start >= track.durationMs) return false
        val wasPlaying = audio.playing
        val rate = model.seekSpeed
        val accelerating = wasPlaying && audio.speedUp(rate)
        if (wasPlaying && !accelerating) audio.pause()
        fastForward = FastForward(start, wasPlaying, SystemClock.elapsedRealtime(), rate, accelerating)
        render()
        return true
    }

    private fun fastForwardPosition(hold: FastForward, duration: Long, now: Long): Long =
        if (player?.atEnd == true) duration
        else if (hold.accelerating) player?.position?.coerceIn(hold.startPosition, duration) ?: hold.startPosition
        else hold.preview(now, duration)

    private fun finishFastForward(commit: Boolean, allowResume: Boolean = true) {
        val hold = fastForward ?: return
        fastForward = null
        val photo = selected ?: return
        val track = currentTrack(photo) ?: return
        val audio = player ?: return
        val target = if (commit) fastForwardPosition(hold, track.durationMs, SystemClock.elapsedRealtime())
            else hold.startPosition
        val resume = allowResume && hold.wasPlaying && target < track.durationMs
        audio.jump(photo.id, track.id, target, resume)
    }

    private fun updateTime(ui: ViewerView) {
        val now = SystemClock.elapsedRealtime()
        val recording = model.recordingState.value?.takeIf { it.photoId == selected?.id }
        ui.recordingTime.isVisible = recording != null
        if (recording != null) ui.recordingTime.text = recording.since?.let { audioTime(now - it) } ?: getString(R.string.saving)
        val duration = currentTrack(selected)?.durationMs ?: 0
        val hold = fastForward
        val position = (if (player?.atEnd == true) duration
            else hold?.let { fastForwardPosition(it, duration, now) } ?: player?.position ?: 0)
            .coerceIn(0, duration)
        val playing = player?.playing == true || (hold?.wasPlaying == true && position < duration)
        val time = audioTime(if (position == 0L) duration else position)
        val fraction = if (duration > 0) position.toFloat() / duration else 0f
        val expanded = ui.play.isVisible && player?.hasStarted == true && player?.atEnd == false
        ui.play.render(ui.play.isVisible && playing, expanded, time, position > 0, fraction)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(PHOTO_ID, selectedId)
        outState.putString(ACTIVE_TRACK_ID, activeTrackId)
        outState.putString(SELECTED_CAPTION_TRACK_ID, selectedCaptionTrackId)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        val photoId = selected?.id
        val trackId = activeTrackId
        val state = player?.snapshot()
        pausedPlayback = if (photoId != null && trackId != null && state != null) {
            ViewerPlaybackState.Entry(
                photoId, trackId,
                fastForward?.let { state.copy(position = it.startPosition, playing = it.wasPlaying, atEnd = false) }
                    ?: state,
            )
        } else null
        finishFastForward(commit = false, allowResume = false)
        player?.pause()
        super.onPause()
    }

    override fun onDestroyView() {
        if (activity?.isChangingConfigurations == true) {
            retainedPlayback.pending = pausedPlayback
        } else {
            model.stopRecording()
        }
        pausedPlayback = null
        val ui = view as? ViewerView
        captionSelection?.dismiss()
        captionEdit?.finish()
        captionEdit = null
        closeCaptionOnBack = null
        pageCallback?.let { ui?.pager?.unregisterOnPageChangeCallback(it) }
        ui?.pager?.adapter = null
        pageCallback = null
        fastForward = null
        player?.release()
        player = null
        super.onDestroyView()
    }

    companion object {
        internal const val PHOTO_ID = "photoId"
        internal const val IMPORT_ORDER = "importOrder"
        internal const val SHARED_PHOTO = "sharedPhoto"
        internal fun photoTransitionName(id: String) = "viewer-photo-$id"
        private const val ACTIVE_TRACK_ID = "activeTrackId"
        private const val SELECTED_CAPTION_TRACK_ID = "selectedCaptionTrackId"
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
    val back = context.iconButton(R.drawable.ic_back, context.getString(R.string.back_to_album), inkColor, Color.TRANSPARENT) {}
    val previous = context.iconButton(R.drawable.ic_previous, context.getString(R.string.previous_photo), inkColor, Color.TRANSPARENT) {}.apply {
        id = R.id.previous_photo
    }
    val next = context.iconButton(R.drawable.ic_next, context.getString(R.string.next_photo), inkColor, Color.TRANSPARENT) {}.apply {
        id = R.id.next_photo
    }
    val more = context.iconButton(R.drawable.ic_more, context.getString(R.string.more_photo_actions), inkColor, Color.TRANSPARENT) {}.apply {
        id = R.id.photo_more
    }
    val captions = context.actionButton(context.getString(R.string.captions)) {}.apply {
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
    val undoCaption = context.iconButton(R.drawable.ic_undo, context.getString(R.string.undo_caption), inkColor, Color.TRANSPARENT) {}
    val redoCaption = context.iconButton(R.drawable.ic_redo, context.getString(R.string.redo_caption), inkColor, Color.TRANSPARENT) {}
    val cancelCaptionEdit = context.actionButton(context.getString(R.string.cancel)) {}
    val saveCaptionEdit = context.actionButton(context.getString(R.string.done)) {}
    private val regularControls = if (landscape) sideControls() else toolbar()
    private val editControls = captionControls().apply { isVisible = false }

    init {
        setBackgroundColor(paperColor)
        val controls = FrameLayout(context).apply {
            addView(regularControls, LayoutParams(-1, -2))
            addView(editControls, LayoutParams(-1, -2))
        }
        addView(LinearLayout(context).apply {
            if (landscape) {
                orientation = LinearLayout.HORIZONTAL
                addView(controls, LinearLayout.LayoutParams(context.dp(144), -1))
                addView(pager, LinearLayout.LayoutParams(0, -1, 1f))
            } else {
                orientation = LinearLayout.VERTICAL
                addView(controls, LinearLayout.LayoutParams(-1, -2))
                addView(pager, LinearLayout.LayoutParams(-1, 0, 1f))
            }
        }, LayoutParams(-1, -1))
        val floatingBottomMargin = context.dp(16)
        addView(play, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = floatingBottomMargin
        })
        addView(record, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = floatingBottomMargin
            marginEnd = context.dp(16)
        })
        addView(recordingTime, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = context.dp(82)
            marginEnd = context.dp(16)
        })
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!play.isVisible || play.expansion == 0f) return
        val gap = context.dp(12)
        val center = if (landscape) width / 2 - context.dp(32) else record.left / 2
        val minLeft = pager.left + gap
        val maxLeft = record.left - play.width - gap
        val expandedLeft = (center - play.width / 2).coerceIn(minLeft, maxOf(minLeft, maxLeft))
        play.offsetLeftAndRight(((expandedLeft - play.left) * play.expansion).roundToInt())
    }

    fun showCaptionControls(editing: Boolean) {
        regularControls.isVisible = !editing
        editControls.isVisible = editing
    }

    fun showCaptionHistory(canUndo: Boolean, canRedo: Boolean) {
        undoCaption.isEnabled = canUndo
        redoCaption.isEnabled = canRedo
        undoCaption.alpha = if (canUndo) 1f else 0.3f
        redoCaption.alpha = if (canRedo) 1f else 0.3f
    }

    private fun captionControls() = LinearLayout(context).apply {
        orientation = if (landscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(context.dp(4), context.dp(3), context.dp(4), context.dp(3))
        val instructions = context.label(context.getString(R.string.caption_gesture_help), 14f).apply { gravity = Gravity.CENTER }
        val history = LinearLayout(context).apply {
            addView(undoCaption, LinearLayout.LayoutParams(target, target))
            addView(redoCaption, LinearLayout.LayoutParams(target, target))
        }
        addView(history, LinearLayout.LayoutParams(-2, target))
        addView(cancelCaptionEdit, LinearLayout.LayoutParams(-2, target))
        if (landscape) addView(instructions, LinearLayout.LayoutParams(-1, target))
        else addView(instructions, LinearLayout.LayoutParams(0, target, 1f))
        addView(saveCaptionEdit, LinearLayout.LayoutParams(-2, target))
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
