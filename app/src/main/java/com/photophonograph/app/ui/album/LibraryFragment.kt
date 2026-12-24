package com.photophonograph.app.ui.album

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.transition.Fade
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.addCallback
import androidx.core.app.SharedElementCallback
import androidx.core.graphics.ColorUtils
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
import androidx.navigation.navOptions
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.navigation.NavigationView
import com.photophonograph.app.R
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.data.library.PhotoLibrary
import com.photophonograph.app.ui.EditorViewModel
import com.photophonograph.app.ui.AlbumSort
import com.photophonograph.app.ui.MainActivity
import com.photophonograph.app.ui.viewer.PhotoViewerFragment
import com.photophonograph.app.ui.common.PhotoDiff
import com.photophonograph.app.ui.common.accentColor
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

class LibraryFragment : Fragment() {
    private val model: EditorViewModel by activityViewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: android.os.Bundle?): View =
        AlbumView(requireContext())

    override fun onViewCreated(view: View, savedInstanceState: android.os.Bundle?) {
        val album = view as AlbumView
        val host = requireActivity() as MainActivity
        val scope = viewLifecycleOwner.lifecycleScope
        var returningId = host.returningPhotoId
        host.returningPhotoId = null
        reenterTransition = returningId?.let { Fade(Fade.IN).apply { duration = 200 } }
        fun visibleThumbnail(id: String): ImageView? {
            val bounds = Rect()
            for (index in 0 until album.gallery.childCount) {
                val tile = album.gallery.getChildViewHolder(album.gallery.getChildAt(index)) as AlbumAdapter.Tile
                if (tile.photoId == id && tile.image.drawable != null && tile.image.getGlobalVisibleRect(bounds)) {
                    return tile.image
                }
            }
            return null
        }
        setExitSharedElementCallback(object : SharedElementCallback() {
            override fun onMapSharedElements(names: List<String>, sharedElements: MutableMap<String, View>) {
                val id = returningId ?: return
                val name = names.firstOrNull() ?: return
                returningId = null
                val image = visibleThumbnail(id)
                if (image == null) sharedElements.remove(name) else sharedElements[name] = image
            }
        })
        returningId?.let { id ->
            postponeEnterTransition(350, TimeUnit.MILLISECONDS)
            scope.launch {
                withTimeoutOrNull(300) {
                    while (visibleThumbnail(id) == null) delay(16)
                }
                startPostponedEnterTransition()
            }
        }
        var editing = false
        var deleting = false
        val selected = mutableSetOf<String>()
        lateinit var adapter: AlbumAdapter
        val editBack = host.onBackPressedDispatcher.addCallback(viewLifecycleOwner, enabled = false) {
            album.cancel.performClick()
        }

        fun renderSelection() {
            editBack.isEnabled = editing
            album.addControls.isVisible = !editing
            album.sort.isEnabled = !editing
            album.openMenu.isEnabled = !editing
            album.setDrawerLockMode(if (editing) DrawerLayout.LOCK_MODE_LOCKED_CLOSED else DrawerLayout.LOCK_MODE_UNLOCKED)
            album.actions.isVisible = editing
            album.cancel.isEnabled = !deleting
            album.delete.isEnabled = selected.isNotEmpty() && !deleting
            album.delete.text = getString(R.string.delete_count, selected.size)
            album.share.isEnabled = selected.isNotEmpty() && !deleting
            album.share.text = getString(R.string.share_count, selected.size)
            adapter.editing = editing
            for (index in 0 until album.gallery.childCount) {
                adapter.bindSelection(album.gallery.getChildViewHolder(album.gallery.getChildAt(index)) as AlbumAdapter.Tile)
            }
        }

        adapter = AlbumAdapter(model.library, scope, selected, click = { id ->
            if (!editing) host.showPhoto(id, thumbnail = visibleThumbnail(id))
            else if (!deleting) {
                if (!selected.add(id)) selected.remove(id)
                renderSelection()
            }
        }, longPress = { id ->
            if (editing) false else {
                editing = true
                selected.add(id)
                renderSelection()
                true
            }
        })
        album.gallery.adapter = adapter
        album.gallery.addOnItemTouchListener(AlbumSelectionDrag(album.gallery, start = { id ->
            if (editing && !deleting) id !in selected else null
        }, select = { id, checked ->
            if (editing && !deleting) {
                val changed = if (checked) selected.add(id) else selected.remove(id)
                if (changed) renderSelection()
            }
        }))
        album.sort.setOnClickListener { anchor ->
            PopupMenu(requireContext(), anchor, Gravity.END).apply {
                AlbumSort.entries.forEach { sort ->
                    menu.add(0, sort.ordinal, sort.ordinal, sort.label).isChecked = sort == model.albumSort.value
                }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    model.setAlbumSort(AlbumSort.entries[item.itemId])
                    true
                }
                show()
            }
        }
        album.cancel.setOnClickListener {
            if (!deleting) {
                selected.clear()
                editing = false
                renderSelection()
            }
        }
        album.share.setOnClickListener {
            if (!deleting && selected.isNotEmpty()) {
                val photos = model.photos.value.associateBy(LibraryPhoto::id)
                host.shareChoices(selected.mapNotNull(photos::get))
            }
        }
        album.delete.setOnClickListener {
            val ids = selected.toSet()
            if (ids.isEmpty() || deleting) return@setOnClickListener
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.album_remove_count, ids.size))
                .setMessage(getString(R.string.album_remove_explanation))
                .setNegativeButton(getString(R.string.cancel), null)
                .setPositiveButton(getString(R.string.delete)) { _, _ ->
                    deleting = true
                    renderSelection()
                    model.removePhotos(ids) { success ->
                        if (this.view !== album) return@removePhotos
                        deleting = false
                        if (success) {
                            selected.clear()
                            editing = false
                        }
                        renderSelection()
                    }
                }
                .show()
        }
        album.add.setOnClickListener { host.addPhoto() }
        album.camera.setOnClickListener { host.requestCamera() }
        album.openMenu.setOnClickListener { album.openDrawer(GravityCompat.START) }
        album.navigation.setNavigationItemSelectedListener { item ->
            val nav = findNavController()
            if (nav.currentDestination?.id != R.id.libraryFragment) return@setNavigationItemSelectedListener false
            // Release the drawer's system back callback before navigation detaches the album.
            album.closeDrawer(GravityCompat.START, false)
            nav.navigate(item.itemId, null, navOptions {
                anim {
                    enter = R.animator.album_page_fade_in
                    exit = R.animator.album_page_fade_out
                    popEnter = R.animator.album_page_fade_in
                    popExit = R.animator.album_page_fade_out
                }
            })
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
                launch {
                    model.albumSort.collect { album.sort.text = getString(R.string.album_sort_dropdown, getString(it.label)) }
                }
                launch {
                    model.photos.collect { photos ->
                        selected.retainAll(photos.map { it.id }.toSet())
                        album.empty.isVisible = photos.isEmpty()
                        adapter.submitList(photos)
                        if (editing) renderSelection()
                    }
                }
            }
        }
    }
}

private class AlbumView(context: Context) : DrawerLayout(context) {
    val openMenu = context.iconButton(R.drawable.ic_menu, context.getString(R.string.open_drawer), inkColor, Color.TRANSPARENT) {}.apply {
        id = R.id.album_menu
    }
    val navigation = NavigationView(context).apply {
        setBackgroundColor(paperColor)
        addHeaderView(context.label(context.getString(R.string.app_name), 22f, bold = true).apply {
            setPadding(context.dp(20), context.dp(24), context.dp(20), context.dp(12))
        })
        menu.add(Menu.NONE, R.id.nearbyShareFragment, 0, R.string.receive_phonograph_photos).setIcon(R.drawable.ic_receive)
        menu.add(Menu.NONE, R.id.settingsFragment, 1, context.getString(R.string.settings)).setIcon(R.drawable.ic_settings)
        menu.add(Menu.NONE, R.id.aboutFragment, 2, context.getString(R.string.about)).setIcon(R.drawable.ic_info)
    }
    val gallery = RecyclerView(context).apply {
        id = R.id.album_grid
        layoutManager = GridLayoutManager(context, (resources.configuration.screenWidthDp / 158).coerceIn(2, 5))
        setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(88))
        clipToPadding = false
    }
    val empty: TextView = context.label(context.getString(R.string.album_empty), 16f, mutedColor).apply {
        gravity = Gravity.CENTER
        setLineSpacing(context.dp(6).toFloat(), 1f)
        setPadding(context.dp(20), 0, context.dp(20), context.dp(80))
    }
    val add = addControl(R.drawable.ic_add, R.string.add_photos).apply { id = R.id.album_add_photo }
    val camera = addControl(R.drawable.ic_camera, R.string.take_photo).apply { id = R.id.album_take_photo }
    val addControls = LinearLayout(context).apply {
        clipChildren = false
        clipToPadding = false
        val buttonSize = context.dp(56)
        addView(camera, LinearLayout.LayoutParams(buttonSize, buttonSize))
        addView(add, LinearLayout.LayoutParams(buttonSize, buttonSize).apply { marginStart = context.dp(10) })
    }
    val sort = Button(context, null, android.R.attr.borderlessButtonStyle)
    val cancel = Button(context, null, android.R.attr.borderlessButtonStyle).apply { text = context.getString(R.string.cancel) }
    val share = Button(context, null, android.R.attr.borderlessButtonStyle)
    val delete = Button(context, null, android.R.attr.borderlessButtonStyle)
    val actions = LinearLayout(context).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        setPadding(context.dp(12), 0, context.dp(12), 0)
        addView(cancel)
        addView(share)
        addView(delete)
        isVisible = false
    }

    init {
        id = R.id.album_drawer
        val album = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(paperColor)
        }
        val title = context.label(context.getString(R.string.my_album), 28f, bold = true).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val toolbar = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), context.dp(8), context.dp(16), context.dp(8))
            addView(openMenu, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
            addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(8) })
            addView(sort, LinearLayout.LayoutParams(-2, -2))
        }
        album.addView(toolbar, LinearLayout.LayoutParams(-1, -2))
        val content = FrameLayout(context).apply { clipChildren = false }
        content.addView(gallery, FrameLayout.LayoutParams(-1, -1))
        content.addView(empty, FrameLayout.LayoutParams(-1, -1))
        content.addView(addControls, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply {
            marginEnd = context.dp(20)
            bottomMargin = context.dp(20)
        })
        album.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        album.addView(actions, LinearLayout.LayoutParams(-1, -2))
        addView(album, LayoutParams(-1, -1))
        val drawerWidth = minOf(280, resources.configuration.screenWidthDp - 56).coerceAtLeast(176)
        addView(navigation, LayoutParams(context.dp(drawerWidth), -1, GravityCompat.START))
    }

    private fun addControl(icon: Int, description: Int) = FloatingActionButton(context).apply {
        setImageResource(icon)
        contentDescription = context.getString(description)
        imageTintList = ColorStateList.valueOf(inkColor)
        backgroundTintList = ColorStateList.valueOf(ColorUtils.blendARGB(accentContainer, accentColor, 0.1f))
        size = FloatingActionButton.SIZE_NORMAL
        shapeAppearanceModel = shapeAppearanceModel.withCornerSize(context.dp(16).toFloat())
        stateListAnimator = null
        elevation = context.dp(1).toFloat()
        translationZ = 0f
    }
}

private class AlbumSelectionDrag(
    private val gallery: RecyclerView,
    private val start: (String) -> Boolean?,
    private val select: (String, Boolean) -> Unit,
) : RecyclerView.SimpleOnItemTouchListener() {
    private val slop = ViewConfiguration.get(gallery.context).scaledTouchSlop
    private val sampleSpacing = gallery.context.dp(16).coerceAtLeast(1)
    private val bounds = Rect()
    private val visited = mutableSetOf<String>()
    private var firstId = ""
    private var checked: Boolean? = null
    private var lastX = 0f
    private var lastY = 0f

    override fun onInterceptTouchEvent(rv: RecyclerView, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                reset()
                val tile = tileAt(event.x, event.y) ?: return false
                if (!tile.marker.isVisible) return false
                bounds.set(0, 0, tile.marker.width, tile.marker.height)
                gallery.offsetDescendantRectToMyCoords(tile.marker, bounds)
                if (!bounds.contains(event.x.toInt(), event.y.toInt())) return false
                checked = start(tile.photoId)
                firstId = tile.photoId
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                val target = checked ?: return false
                val distance = maxOf(kotlin.math.abs(event.x - lastX), kotlin.math.abs(event.y - lastY))
                if (distance > slop) {
                    gallery.parent.requestDisallowInterceptTouchEvent(true)
                    visit(firstId, target)
                    follow(event, target)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> reset()
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, event: MotionEvent) {
        val target = checked ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> follow(event, target)
            MotionEvent.ACTION_UP -> {
                follow(event, target)
                reset()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> reset()
        }
    }

    private fun follow(event: MotionEvent, target: Boolean) {
        for (index in 0 until event.historySize) {
            followTo(event.getHistoricalX(index), event.getHistoricalY(index), target)
        }
        followTo(event.x, event.y, target)
    }

    private fun followTo(x: Float, y: Float, target: Boolean) {
        val dx = x - lastX
        val dy = y - lastY
        val steps = kotlin.math.ceil(maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) / sampleSpacing)
            .toInt().coerceAtLeast(1)
        for (step in 1..steps) {
            val fraction = step.toFloat() / steps
            tileAt(lastX + dx * fraction, lastY + dy * fraction)?.let { visit(it.photoId, target) }
        }
        lastX = x
        lastY = y
    }

    private fun tileAt(x: Float, y: Float): AlbumAdapter.Tile? {
        val child = gallery.findChildViewUnder(x, y) ?: return null
        val tile = gallery.getChildViewHolder(child) as AlbumAdapter.Tile
        return tile.takeIf { it.bindingAdapterPosition != RecyclerView.NO_POSITION }
    }

    private fun visit(id: String, target: Boolean) {
        if (visited.add(id)) select(id, target)
    }

    private fun reset() {
        checked = null
        visited.clear()
    }
}

private class AlbumAdapter(
    private val library: PhotoLibrary,
    private val scope: CoroutineScope,
    private val selected: Set<String>,
    private val click: (String) -> Unit,
    private val longPress: (String) -> Boolean,
) : ListAdapter<LibraryPhoto, AlbumAdapter.Tile>(PhotoDiff) {
    var editing = false

    fun bindSelection(tile: Tile) {
        val checked = tile.photoId in selected
        tile.marker.isVisible = editing
        tile.circle.setColor(if (checked) Color.WHITE else Color.TRANSPARENT)
        tile.itemView.isSelected = editing && checked
        ViewCompat.setStateDescription(tile.itemView, if (!editing) null else if (checked) tile.itemView.context.getString(R.string.selected) else tile.itemView.context.getString(R.string.not_selected))
    }
    private val thumbnails = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    init { stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Tile(parent.context)

    override fun onBindViewHolder(holder: Tile, position: Int) {
        val photo = getItem(position)
        holder.request?.cancel()
        holder.title.text = photo.name
        val context = holder.itemView.context
        val summary = photo.audioSummary(context)
        holder.status.text = summary
        holder.itemView.contentDescription = context.getString(R.string.album_photo_description, photo.name, summary)
        holder.photoId = photo.id
        holder.image.transitionName = "album-photo-${photo.id}"
        bindSelection(holder)
        holder.itemView.setOnClickListener {
            if (holder.bindingAdapterPosition != RecyclerView.NO_POSITION) click(photo.id)
        }
        holder.itemView.setOnLongClickListener {
            holder.bindingAdapterPosition != RecyclerView.NO_POSITION && longPress(photo.id)
        }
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
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(context.dp(2), Color.WHITE)
        }
        val marker = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x99000000.toInt())
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isVisible = false
            addView(View(context).apply { background = circle },
                FrameLayout.LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER))
        }
        var photoId: String = ""
        var request: Job? = null

        init {
            val card = itemView as LinearLayout
            val preview = FrameLayout(context).apply {
                addView(image, FrameLayout.LayoutParams(-1, -1))
                addView(marker, FrameLayout.LayoutParams(context.dp(36), context.dp(36), Gravity.TOP or Gravity.END)
                    .apply { setMargins(context.dp(6), context.dp(6), context.dp(6), 0) })
            }
            card.addView(preview, LinearLayout.LayoutParams(-1, context.dp(134)))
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
