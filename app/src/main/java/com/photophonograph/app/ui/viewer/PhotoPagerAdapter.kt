package com.photophonograph.app.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.PhotoCaption
import com.photophonograph.app.data.library.PhotoLibrary
import com.photophonograph.app.ui.CaptionVisibility
import com.photophonograph.app.ui.common.PhotoDiff
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.viewerColor
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

internal const val STANDALONE_CAPTION_NUMBER = 0

internal class PhotoPagerAdapter(
    private val library: PhotoLibrary,
    private val scope: CoroutineScope,
    private var captionVisibility: CaptionVisibility,
    private val hiddenCaptionNumbers: (String) -> Set<Int>,
    private val editCaption: (String, String?, PhotoPageView) -> Unit,
    private val selectTrack: (String, String?) -> Unit,
    private var captionsRevealed: Boolean = true,
) : ListAdapter<LibraryPhoto, PhotoPagerAdapter.Page>(PhotoDiff) {
    private data class CaptionPreview(val photoId: String, val hidden: Set<Int>)

    private val attachedPages = mutableSetOf<Page>()
    private var preview: CaptionPreview? = null
    private var playbackPhotoId: String? = null
    private var playbackTrackId: String? = null

    fun showPlaybackTrack(photoId: String?, trackId: String?) {
        if (photoId == playbackPhotoId && trackId == playbackTrackId) return
        playbackPhotoId = photoId
        playbackTrackId = trackId
        attachedPages.forEach { page ->
            page.view.selectPlaybackCaption(trackId.takeIf { page.entry?.id == photoId })
        }
    }

    fun resetZoom(photoId: String) {
        attachedPages.firstOrNull { it.id == photoId }?.view?.photo?.resetZoom()
    }

    fun transitionPhoto(photoId: String) = attachedPages.firstOrNull {
        it.entry?.id == photoId && it.view.photo.drawable != null && it.view.photo.isLaidOut
    }?.view?.photo

    fun revealCaptions(reveal: Boolean) {
        if (captionsRevealed == reveal) return
        captionsRevealed = reveal
        attachedPages.forEach { it.view.revealCaptions(reveal, animate = reveal) }
    }

    fun showCaptions(visibility: CaptionVisibility) {
        if (captionVisibility == visibility) return
        captionVisibility = visibility
        notifyItemRangeChanged(0, itemCount, CaptionVisibilityChanged)
    }

    fun previewCaptions(photoId: String, hidden: Set<Int>?) {
        preview = hidden?.let { CaptionPreview(photoId, it) }
        attachedPages.forEach { page ->
            page.entry?.takeIf { it.id == photoId }?.let { bindCaption(page, it) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Page(PhotoPageView(parent.context).apply {
        layoutParams = ViewGroup.LayoutParams(-1, -1)
    }).also { page ->
        page.view.onSelectTrack = { trackId -> page.entry?.let { selectTrack(it.id, trackId) } }
        page.view.onEditCaption = { trackId -> page.entry?.let { editCaption(it.id, trackId, page.view) } }
    }

    override fun onBindViewHolder(holder: Page, position: Int) {
        val photo = getItem(position)
        if (holder.entry?.id != photo.id) holder.view.setCaptions(emptyMap(), enabled = false)
        holder.entry = photo
        bindCaption(holder, photo)
        holder.view.photo.contentDescription = photo.name
        holder.view.photo.transitionName = PhotoViewerFragment.photoTransitionName(photo.id)
        if (holder.id == photo.id) return
        holder.request?.cancel()
        holder.id = photo.id
        holder.view.setPhoto(null)
        holder.request = scope.launch {
            try {
                holder.view.setPhoto(library.preview(photo.id, 2000))
            } catch (_: IOException) {
                holder.id = null
            }
        }
    }

    override fun onBindViewHolder(holder: Page, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == CaptionVisibilityChanged }) {
            bindCaption(holder, getItem(position))
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: Page) {
        holder.request?.cancel()
        holder.id = null
        holder.entry = null
        holder.view.setCaptions(emptyMap(), enabled = false)
        holder.view.setPhoto(null)
        super.onViewRecycled(holder)
    }

    override fun onViewAttachedToWindow(holder: Page) {
        super.onViewAttachedToWindow(holder)
        attachedPages += holder
        holder.entry?.let { bindCaption(holder, it) }
    }

    override fun onViewDetachedFromWindow(holder: Page) {
        attachedPages -= holder
        holder.view.photo.resetZoom()
        super.onViewDetachedFromWindow(holder)
    }

    internal class Page(val view: PhotoPageView) : RecyclerView.ViewHolder(view) {
        var request: Job? = null
        var id: String? = null
        var entry: LibraryPhoto? = null
    }

    private fun bindCaption(page: Page, photo: LibraryPhoto) {
        page.view.revealCaptions(captionsRevealed, animate = false)
        val draft = preview?.takeIf { it.photoId == photo.id }
        val hidden = draft?.hidden ?: hiddenCaptionNumbers(photo.id)
        val tracks = photo.tracks
        val captions: Map<String?, PhotoCaption> = if (tracks.isEmpty()) {
            if (STANDALONE_CAPTION_NUMBER in hidden) emptyMap() else mapOf(null to photo.standaloneCaption)
        } else {
            tracks.filterNot { it.number in hidden }.associate { it.id to it.caption }
        }
        page.view.setCaptions(captions, captionVisibility.forPhoto(photo.id) || draft != null)
        page.view.selectPlaybackCaption(playbackTrackId.takeIf { photo.id == playbackPhotoId })
    }

    private data object CaptionVisibilityChanged
}

internal class PhotoPageView(context: Context) : FrameLayout(context) {
    val photo = ZoomPhotoView(context)
    var onSelectTrack: (String?) -> Unit = {}
    var onEditCaption: (String?) -> Unit = {}
    var editor: CaptionEditor? = null
    private var boxes = emptyMap<String?, CaptionBox>()
    private val captionGap = context.dp(6)
    private var bitmap: Bitmap? = null
    private var captionsRevealed = true

    init {
        setBackgroundColor(viewerColor)
        addView(photo, LayoutParams(-1, -1))
    }

    fun setPhoto(value: Bitmap?) {
        bitmap = value
        photo.showPhoto(value)
        requestLayout()
    }

    fun setCaptions(captions: Map<String?, PhotoCaption>, enabled: Boolean) {
        val visible = captions.filterValues { it.text.isNotBlank() }
        (boxes.keys - visible.keys).forEach { trackId -> removeView(boxes.getValue(trackId)) }
        boxes = visible.mapValues { (trackId, caption) ->
            val box = boxes[trackId] ?: CaptionBox(context).also {
                if (trackId != null) {
                    it.setOnClickListener { onSelectTrack(trackId) }
                    it.onClearSelection = { onSelectTrack(null) }
                }
                it.onEdit = {
                    val active = editor
                    if (active == null) onEditCaption(trackId) else active.select(it)
                }
                it.alpha = if (captionsRevealed) 1f else 0f
                addView(it, LayoutParams(0, -2, Gravity.TOP or Gravity.LEFT))
            }
            box.apply { show(caption.text, caption.bounds, enabled) }
        }
    }

    fun selectPlaybackCaption(trackId: String?) {
        boxes.forEach { (id, box) -> box.isSelected = trackId != null && id == trackId }
    }

    fun revealCaptions(reveal: Boolean, animate: Boolean) {
        if (captionsRevealed == reveal) return
        captionsRevealed = reveal
        boxes.values.forEach { box ->
            box.animate().cancel()
            if (animate) box.animate().alpha(1f).setDuration(160).start()
            else box.alpha = if (reveal) 1f else 0f
        }
    }

    fun beginEdit(photoId: String, trackId: String?, historyChanged: (Boolean, Boolean) -> Unit): CaptionEditor? {
        val visible = boxes.filterValues { it.isShown && it.width > 0 && it.height > 0 }
        val first = visible[trackId] ?: return null
        return CaptionEditor(this, photoId, visible, first, historyChanged).also { editor = it }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        boxes.values.forEach { if (it.isVisible) it.fitRotation() }
        editor?.positionHandles()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        boxes.values.forEach { it.place(bitmap, width, height) }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (editor != null) return

        val visible = boxes.values.filter { it.isVisible }.sortedByDescending(CaptionBox::hasSavedBounds)
        if (visible.size < 2 || positionCaptions(visible)) return

        // Limit long captions to their share of the viewport when their measured heights cannot fit.
        val areaHeight = visible.first().areaHeight
        val gap = minOf(captionGap, areaHeight / (visible.size * 2))
        val maxHeight = ((areaHeight - gap * (visible.size - 1)) / visible.size).coerceAtLeast(1)
        visible.forEach { it.limitDisplayHeight(maxHeight) }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val frames = visible.map { it.measuredFrame() }
        val stackedHeight = frames.sumOf { it.height() } + gap * (visible.size - 1)
        var top = frames.minOf { it.top }.coerceAtMost((areaHeight - stackedHeight).coerceAtLeast(0))
        visible.zip(frames).forEach { (box, rect) ->
            box.positionAt(top)
            top += rect.height() + gap
        }
    }

    private fun positionCaptions(boxes: List<CaptionBox>): Boolean {
        val placed = mutableListOf<Rect>()
        for (box in boxes) {
            val rect = box.measuredFrame()
            val rows = placed.filter { rect.left < it.right && rect.right > it.left }
            val candidates = listOf(rect.top) + rows.flatMap {
                listOf(it.bottom + captionGap, it.top - rect.height() - captionGap)
            }
            val top = candidates.filter { y ->
                y >= 0 && y + rect.height() <= box.areaHeight && rows.all {
                    y + rect.height() + captionGap <= it.top || y >= it.bottom + captionGap
                }
            }.minByOrNull { abs(it - rect.top) } ?: return false
            rect.offsetTo(rect.left, top)
            placed += rect
        }
        boxes.zip(placed).forEach { (box, rect) -> box.positionAt(rect.top) }
        return true
    }
}
