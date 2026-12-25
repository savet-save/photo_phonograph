package com.photophonograph.app.ui.viewer

import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.photophonograph.app.R
import com.photophonograph.app.data.library.CaptionBounds
import com.photophonograph.app.data.library.LibraryPhoto
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.iconButton
import com.photophonograph.app.ui.common.inkColor
import kotlin.math.abs
import kotlin.math.atan2

/** One history for all visible captions, with one entry per completed gesture. */
internal class CaptionEditor(
    private val page: PhotoPageView,
    val photoId: String,
    private val boxes: Map<String?, CaptionBox>,
    first: CaptionBox,
    private val historyChanged: (Boolean, Boolean) -> Unit,
) {
    private data class Change(val box: CaptionBox, val before: CaptionBounds, val after: CaptionBounds?)

    private val initial = boxes.values.associateWith { it.beginEdit() }
    private val committed = initial.toMutableMap()
    private val limits = boxes.values.associateWith { it.heightLimit() }
    private val undo = ArrayDeque<Change>()
    private val redo = ArrayDeque<Change>()
    private var selected: CaptionBox? = null
    private val context = page.context
    private val delete = handle(R.drawable.ic_delete_caption, R.string.delete_caption) { commit(null) }
    private val rotate = handle(R.drawable.ic_rotate_caption, R.string.rotate_caption) {
        selected?.draft?.let { commit(it.copy(rotation = (it.rotation + 15f) % 360f)) }
    }
    private var rotationStart: CaptionBounds? = null
    private var centerX = 0f
    private var centerY = 0f
    private var startAngle = 0f
    private var dragging = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val location = IntArray(2)

    init {
        boxes.values.forEach { box ->
            box.onChange = { if (box == selected) commit(it) }
        }
        rotate.setOnTouchListener { _, event -> rotateTouch(event) }
        select(first)
        updateHistory()
    }

    private fun handle(icon: Int, description: Int, click: () -> Unit) =
        context.iconButton(icon, context.getString(description), inkColor, Color.WHITE, click).apply {
            translationZ = context.dp(4).toFloat()
            val size = context.dp(36)
            page.addView(this, FrameLayout.LayoutParams(size, size))
        }

    fun isValidFor(photo: LibraryPhoto) = boxes.keys.all { id ->
        if (id == null) !photo.hasAudio && photo.standaloneCaption.text.isNotBlank()
        else photo.tracks.any { it.id == id && it.caption.text.isNotBlank() }
    }

    fun select(box: CaptionBox?) {
        if (selected == box) return
        selected?.selectedForEdit = false
        selected = box
        box?.selectedForEdit = true
        delete.isVisible = box != null
        rotate.isVisible = box != null
        page.requestLayout()
    }

    fun positionHandles() {
        val box = selected ?: return
        val corners = floatArrayOf(box.width.toFloat(), 0f, box.width.toFloat(), box.height.toFloat())
        box.matrix.mapPoints(corners)
        fun position(button: View, index: Int) {
            button.x = (box.left + corners[index] - button.width / 2f)
                .coerceIn(0f, (page.width - button.width).coerceAtLeast(0).toFloat())
            button.y = (box.top + corners[index + 1] - button.height / 2f)
                .coerceIn(0f, (page.height - button.height).coerceAtLeast(0).toFloat())
        }
        position(delete, 0)
        position(rotate, 2)
    }

    private fun rotateTouch(event: MotionEvent): Boolean {
        val box = selected ?: return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            page.getLocationOnScreen(location)
            centerX = location[0] + box.x + box.width / 2f
            centerY = location[1] + box.y + box.height / 2f
        }
        val x = event.rawX - centerX
        val y = event.rawY - centerY
        val angle = Math.toDegrees(atan2(y, x).toDouble()).toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                page.requestDisallowInterceptTouchEvent(true)
                rotationStart = box.draft
                startAngle = angle
                dragging = false
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val start = rotationStart ?: return true
                val delta = (angle - startAngle + 540f) % 360f - 180f
                if (abs(Math.toRadians(delta.toDouble())) * kotlin.math.hypot(x, y) > slop) dragging = true
                if (dragging) box.draft = start.copy(rotation = (start.rotation + delta) % 360f)
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (dragging) commit(box.draft) else rotate.performClick()
                    rotationStart = null
                    page.requestDisallowInterceptTouchEvent(false)
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                rotationStart?.let { box.draft = it }
                rotationStart = null
                page.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun commit(bounds: CaptionBounds?) {
        val box = selected ?: return
        val previous = committed[box] ?: return
        if (previous == bounds) return
        undo.addLast(Change(box, previous, bounds))
        redo.clear()
        applyChange(box, bounds)
    }

    fun undo() {
        val change = undo.removeLastOrNull() ?: return
        redo.addLast(change)
        applyChange(change.box, change.before)
    }

    fun redo() {
        val change = redo.removeLastOrNull() ?: return
        undo.addLast(change)
        applyChange(change.box, change.after)
    }

    private fun applyChange(box: CaptionBox, bounds: CaptionBounds?) {
        if (bounds == null) committed.remove(box) else committed[box] = bounds
        box.deleted = bounds == null
        box.draft = bounds
        select(if (bounds != null) box else boxes.values.firstOrNull { !it.deleted })
        updateHistory()
    }

    private fun updateHistory() = historyChanged(undo.isNotEmpty(), redo.isNotEmpty())

    fun finish(): Map<String?, CaptionBounds?> {
        val changes = mutableMapOf<String?, CaptionBounds?>()
        for ((id, box) in boxes) {
            val before = initial.getValue(box)
            val after = committed[box]
            if (after != before) {
                // Moving a short caption must preserve its room for future lines.
                changes[id] = if (after != null && after.height == before.height) {
                    after.copy(height = minOf(limits.getValue(box), 1f - after.top))
                } else after
            }
            box.endEdit()
        }
        page.removeView(delete)
        page.removeView(rotate)
        page.editor = null
        return changes
    }
}
