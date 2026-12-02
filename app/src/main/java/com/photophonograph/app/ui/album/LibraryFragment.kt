package com.photophonograph.app.ui.album

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.navigation.NavigationView
import com.photophonograph.app.R
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.PhotoLibrary
import com.photophonograph.app.ui.EditorViewModel
import com.photophonograph.app.ui.MainActivity
import com.photophonograph.app.ui.common.PhotoDiff
import com.photophonograph.app.ui.common.accentContainer
import com.photophonograph.app.ui.common.audioSummary
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.iconButton
import com.photophonograph.app.ui.common.inkColor
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.mutedColor
import com.photophonograph.app.ui.common.paperColor
import com.photophonograph.app.ui.common.rounded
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
        album.openMenu.setOnClickListener { album.openDrawer(GravityCompat.START) }
        album.navigation.setNavigationItemSelectedListener { item ->
            album.closeDrawer(GravityCompat.START, false)
            findNavController().navigate(item.itemId)
            true
        }
        val drawerBack = host.onBackPressedDispatcher.addCallback(viewLifecycleOwner, enabled = false) {
            album.closeDrawer(GravityCompat.START)
        }
        album.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                drawerBack.isEnabled = slideOffset > 0f
            }

            override fun onDrawerOpened(drawerView: View) { drawerBack.isEnabled = true }
            override fun onDrawerClosed(drawerView: View) { drawerBack.isEnabled = false }
        })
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

private class AlbumView(context: Context) : DrawerLayout(context) {
    val openMenu = context.iconButton(R.drawable.ic_menu, "打开侧边菜单", inkColor, Color.TRANSPARENT) {}.apply {
        id = R.id.album_menu
    }
    val navigation = NavigationView(context).apply {
        setBackgroundColor(paperColor)
        addHeaderView(context.label(context.getString(R.string.app_name), 22f, bold = true).apply {
            setPadding(context.dp(20), context.dp(24), context.dp(20), context.dp(12))
        })
        menu.add(Menu.NONE, R.id.settingsFragment, 0, "设置").setIcon(R.drawable.ic_settings)
        menu.add(Menu.NONE, R.id.aboutFragment, 1, "关于").setIcon(R.drawable.ic_info)
    }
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
        id = R.id.album_drawer
        val album = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(paperColor)
        }
        val title = context.label("我的相册", 28f, bold = true).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val toolbar = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), context.dp(8), context.dp(16), context.dp(8))
            addView(openMenu, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
            addView(title, LinearLayout.LayoutParams(-1, -2).apply { marginStart = context.dp(8) })
        }
        album.addView(toolbar, LinearLayout.LayoutParams(-1, -2))
        val content = FrameLayout(context)
        content.addView(gallery, FrameLayout.LayoutParams(-1, -1))
        content.addView(empty, FrameLayout.LayoutParams(-1, -1))
        content.addView(add, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply {
            marginEnd = context.dp(20)
            bottomMargin = context.dp(20)
        })
        album.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(album, LayoutParams(-1, -1))
        val drawerWidth = minOf(280, resources.configuration.screenWidthDp - 56).coerceAtLeast(176)
        addView(navigation, LayoutParams(context.dp(drawerWidth), -1, GravityCompat.START))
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
