package com.photophonograph.app.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.photophonograph.app.R
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.PhotoLibrary
import com.photophonograph.app.ui.common.PhotoDiff
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.rounded
import com.photophonograph.app.ui.common.viewerColor
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class PhotoPagerAdapter(
    private val library: PhotoLibrary,
    private val scope: CoroutineScope,
) : ListAdapter<LibraryPhoto, PhotoPagerAdapter.Page>(PhotoDiff) {
    private val attachedPages = mutableSetOf<Page>()
    private var captionsVisible = false

    fun resetZoom(photoId: String) {
        attachedPages.firstOrNull { it.id == photoId }?.view?.photo?.resetZoom()
    }

    fun showCaptions(visible: Boolean) {
        if (captionsVisible == visible) return
        captionsVisible = visible
        notifyItemRangeChanged(0, itemCount, CaptionVisibility)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Page(PhotoPageView(parent.context).apply {
        layoutParams = ViewGroup.LayoutParams(-1, -1)
    })

    override fun onBindViewHolder(holder: Page, position: Int) {
        val photo = getItem(position)
        holder.view.setCaption(photo.transcript, captionsVisible)
        holder.view.photo.contentDescription = photo.name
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
        if (payloads.isNotEmpty() && payloads.all { it == CaptionVisibility }) {
            holder.view.setCaption(getItem(position).transcript, captionsVisible)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: Page) {
        holder.request?.cancel()
        holder.id = null
        holder.view.setPhoto(null)
        super.onViewRecycled(holder)
    }

    override fun onViewAttachedToWindow(holder: Page) {
        super.onViewAttachedToWindow(holder)
        attachedPages += holder
    }

    override fun onViewDetachedFromWindow(holder: Page) {
        attachedPages -= holder
        holder.view.photo.resetZoom()
        super.onViewDetachedFromWindow(holder)
    }

    internal class Page(val view: PhotoPageView) : RecyclerView.ViewHolder(view) {
        var request: Job? = null
        var id: String? = null
    }

    private data object CaptionVisibility
}

internal class PhotoPageView(context: Context) : FrameLayout(context) {
    val photo = ZoomPhotoView(context)
    private val caption = context.label("", 16f, Color.WHITE).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        setLineSpacing(context.dp(4).toFloat(), 1.16f)
        setPadding(context.dp(15), context.dp(10), context.dp(15), context.dp(10))
    }
    private val overlay = CaptionScroll(context).apply {
        id = R.id.caption_overlay
        background = context.rounded(0xE8212724.toInt(), 14)
        clipToOutline = true
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        isVisible = false
        addView(caption, FrameLayout.LayoutParams(-1, -2))
    }
    private var bitmap: Bitmap? = null
    private var captionsVisible = false

    init {
        setBackgroundColor(viewerColor)
        addView(photo, LayoutParams(-1, -1))
        addView(overlay, LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
    }

    fun setPhoto(value: Bitmap?) {
        bitmap = value
        photo.showPhoto(value)
        positionCaption()
    }

    fun setCaption(text: String, visible: Boolean) {
        if (caption.text.toString() != text) {
            caption.text = text
            overlay.scrollTo(0, 0)
        }
        if (!captionsVisible && visible) overlay.scrollTo(0, 0)
        captionsVisible = visible
        positionCaption()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        positionCaption()
    }

    private fun positionCaption() {
        val value = bitmap
        overlay.isVisible = value != null && captionsVisible && caption.text.isNotBlank() && width > 0 && height > 0
        if (!overlay.isVisible || value == null) return
        val scale = minOf(width.toFloat() / value.width, height.toFloat() / value.height)
        val imageWidth = (value.width * scale).toInt()
        val imageHeight = (value.height * scale).toInt()
        val inset = minOf(context.dp(12), imageWidth / 10, imageHeight / 10)
        val capHeight = minOf((imageHeight * 0.6).toInt(), imageHeight - inset * 2).coerceAtLeast(1)
        val captionTop = (height - imageHeight) / 2 + inset
        overlay.maxHeight = capHeight
        overlay.layoutParams = LayoutParams(
            (imageWidth - inset * 2).coerceIn(1, context.dp(560)), -2,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply { topMargin = captionTop }
        // Long captions use a start-aligned reading column with the same padding as short lyrics.
        val available = (overlay.layoutParams.width - context.dp(30)).coerceAtLeast(1)
        val singleLine = caption.paint.measureText(caption.text.toString()) <= available && '\n' !in caption.text
        caption.gravity = Gravity.TOP or if (singleLine) Gravity.CENTER_HORIZONTAL else Gravity.START
    }

    private class CaptionScroll(context: Context) : ScrollView(context) {
        var maxHeight = 1
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = MeasureSpec.getSize(heightMeasureSpec)
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeight
                else minOf(limit, maxHeight)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }
}
