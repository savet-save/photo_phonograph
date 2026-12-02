package com.photophonograph.app

import android.content.Context
import android.graphics.Bitmap
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class LibraryFragment : Fragment() {
    private val model: EditorViewModel by activityViewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: android.os.Bundle?): View =
        AlbumView(requireContext())

    override fun onViewCreated(view: View, savedInstanceState: android.os.Bundle?) {
        val album = view as AlbumView
        val host = requireActivity() as MainActivity
        val scope = viewLifecycleOwner.lifecycleScope
        val adapter = AlbumAdapter(model.library, scope) { id -> host.showPhoto(id) }
        album.gallery.adapter = adapter
        album.add.setOnClickListener { host.addPhoto() }
        scope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.photos.collect { photos ->
                    album.empty.isVisible = photos.isEmpty()
                    adapter.submitList(photos)
                }
            }
        }
    }
}

private class AlbumView(context: Context) : LinearLayout(context) {
    val gallery = RecyclerView(context).apply {
        id = R.id.album_grid
        layoutManager = GridLayoutManager(context, (resources.configuration.screenWidthDp / 158).coerceIn(2, 5))
        setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(88))
        clipToPadding = false
    }
    val empty: TextView = context.label("还没有照片\n点「添加照片」开始留声", 16f, mutedColor).apply {
        gravity = Gravity.CENTER
        setLineSpacing(context.dp(6).toFloat(), 1f)
        setPadding(context.dp(20), 0, context.dp(20), context.dp(80))
    }
    val add = ExtendedFloatingActionButton(context).apply {
        text = "添加照片"
        setIconResource(R.drawable.ic_add)
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(paperColor)
        val title = context.label("我的相册", 28f, bold = true).apply {
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(12))
            ViewCompat.setAccessibilityHeading(this, true)
        }
        addView(title, LayoutParams(-1, -2))
        val content = FrameLayout(context)
        content.addView(gallery, FrameLayout.LayoutParams(-1, -1))
        content.addView(empty, FrameLayout.LayoutParams(-1, -1))
        content.addView(add, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply {
            marginEnd = context.dp(20)
            bottomMargin = context.dp(20)
        })
        addView(content, LayoutParams(-1, 0, 1f))
    }
}

private class AlbumAdapter(
    private val library: PhotoLibrary,
    private val scope: CoroutineScope,
    private val open: (String) -> Unit,
) : ListAdapter<LibraryPhoto, AlbumAdapter.Tile>(PhotoDiff) {
    private val thumbnails = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    init { stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Tile(parent.context)

    override fun onBindViewHolder(holder: Tile, position: Int) {
        val photo = getItem(position)
        holder.request?.cancel()
        holder.title.text = photo.name
        holder.status.text = photo.audioSummary()
        holder.itemView.contentDescription = photo.name + "，" + photo.audioSummary()
        holder.itemView.setOnClickListener { open(photo.id) }
        val cached = thumbnails.get(photo.id)
        holder.image.setImageBitmap(cached)
        if (cached == null) holder.request = scope.launch {
            try {
                val bitmap = library.preview(photo.id, 360)
                thumbnails.put(photo.id, bitmap)
                holder.image.setImageBitmap(bitmap)
            } catch (_: IOException) {
                // The next Room update removes a tile whose file is gone.
            }
        }
    }

    override fun onViewRecycled(holder: Tile) {
        holder.request?.cancel()
        holder.image.setImageDrawable(null)
        super.onViewRecycled(holder)
    }

    class Tile(context: Context) : RecyclerView.ViewHolder(
        LinearLayout(context).apply {
            val margin = context.dp(6)
            layoutParams = RecyclerView.LayoutParams(-1, -2).apply { setMargins(margin, margin, margin, margin) }
            background = context.rounded(android.graphics.Color.WHITE, 14)
            clipToOutline = true
            orientation = LinearLayout.VERTICAL
            isFocusable = true
        },
    ) {
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(accentContainer)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val title = context.label("", 14f, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val status = context.label("", 12f, mutedColor).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        var request: Job? = null

        init {
            val card = itemView as LinearLayout
            card.addView(image, LinearLayout.LayoutParams(-1, context.dp(134)))
            val labels = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(9))
                addView(title)
                addView(status)
            }
            card.addView(labels, LinearLayout.LayoutParams(-1, -2))
        }
    }
}

internal object PhotoDiff : DiffUtil.ItemCallback<LibraryPhoto>() {
    override fun areItemsTheSame(oldItem: LibraryPhoto, newItem: LibraryPhoto) = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: LibraryPhoto, newItem: LibraryPhoto) = oldItem == newItem
}
