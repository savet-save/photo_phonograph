package com.photophonograph.app.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.photophonograph.app.R
import com.photophonograph.app.data.library.CaptionBounds
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.rounded
import kotlin.math.abs
import kotlin.math.roundToInt

internal class CaptionBox(context: Context) : FrameLayout(context) {
    var onEdit: () -> Unit = {}

    private val body = context.label("", 16f, Color.WHITE).apply {
        setLineSpacing(context.dp(4).toFloat(), 1.16f)
        setPadding(context.dp(15), context.dp(10), context.dp(15), context.dp(10))
        ellipsize = TextUtils.TruncateAt.END
    }
    private val frame = Rect()
    private val startFrame = Rect()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC0FFDD.toInt() }
    private val gutter = context.dp(8)
    private val handleInset = context.dp(8).toFloat()
    private val handleTouch = context.dp(28)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val activateEdit = Runnable { requestEdit() }
    private var savedBounds: CaptionBounds? = null
    private var captionsEnabled = false
    private var areaWidth = 0
    var areaHeight = 0
        private set
    private var displayHeightLimit = Int.MAX_VALUE
    private var edit: EditSession? = null
    val isEditing get() = edit != null
    val hasSavedBounds get() = savedBounds != null
    private var startX = 0f
    private var startY = 0f
    private var gesture: Gesture? = null

    init {
        id = R.id.caption_overlay
        background = context.rounded(0xE8212724.toInt(), 14)
        clipToOutline = true
        isVisible = false
        addView(body, LayoutParams(-1, -2))
        ViewCompat.addAccessibilityAction(body, context.getString(R.string.adjust_caption_bounds)) { _, _ ->
            requestEdit()
            true
        }
    }

    fun show(text: String, bounds: CaptionBounds?, enabled: Boolean) {
        val textChanged = !TextUtils.equals(body.text, text)
        if (!textChanged && savedBounds == bounds && captionsEnabled == enabled) return
        if (textChanged) body.text = text
        savedBounds = bounds
        captionsEnabled = enabled
        requestLayout()
    }

    fun place(bitmap: Bitmap?, width: Int, height: Int) {
        limitDisplayHeight(Int.MAX_VALUE)
        areaWidth = width - 2 * gutter
        areaHeight = height - gutter - context.dp(76)
        isVisible = bitmap != null && captionsEnabled && body.text.isNotBlank() && areaWidth > 0 && areaHeight > 0
        if (!isVisible || bitmap == null) return
        val editing = edit
        val stored = editing?.bounds ?: savedBounds
        val previousHeight = frame.height()
        if (stored == null) {
            val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
            val imageWidth = (bitmap.width * scale).roundToInt()
            val imageHeight = (bitmap.height * scale).roundToInt()
            val boxWidth = (imageWidth - 2 * gutter).coerceIn(minWidth(), minOf(context.dp(560), areaWidth))
            fitFrame((areaWidth - boxWidth) / 2, (height - imageHeight) / 2,
                boxWidth, (imageHeight * 0.6f).roundToInt())
        } else {
            fitFrame((stored.left * areaWidth).roundToInt(), (stored.top * areaHeight).roundToInt(),
                (stored.width * areaWidth).roundToInt(), (stored.height * areaHeight).roundToInt(),
                minimumHeight = if (editing == null) minHeight() else 1)
        }
        if (frame.height() != previousHeight) forceLayout()
        (layoutParams as LayoutParams).apply {
            this.width = frame.width()
            this.height = if (editing == null) -2 else frame.height()
            leftMargin = frame.left + gutter
        }
        positionAt(frame.top)
    }

    fun limitDisplayHeight(height: Int) {
        if (height == displayHeightLimit) return
        displayHeightLimit = height
        forceLayout()
    }

    fun measuredFrame() = Rect(frame.left, frame.top, frame.right, frame.top + measuredHeight)

    fun positionAt(top: Int) {
        frame.offsetTo(frame.left, top)
        (layoutParams as LayoutParams).topMargin = top + gutter
    }

    fun beginEdit(): Boolean {
        if (edit != null || !isShown || frame.isEmpty || height <= 0) return false
        val heightLimit = frame.height().toFloat() / areaHeight
        frame.bottom = frame.top + height
        edit = EditSession(normalizedFrame(), heightLimit)
        translationZ = context.dp(2).toFloat()
        stopGesture()
        requestLayout()
        invalidate()
        return true
    }

    fun finishEdit(save: Boolean): CaptionBounds? {
        val session = edit ?: return null
        edit = null
        translationZ = 0f
        stopGesture()
        requestLayout()
        invalidate()
        val bounds = session.bounds
        if (!save || bounds == session.initial) return null
        if (bounds.height != session.initial.height) return bounds
        return bounds.copy(height = minOf(session.heightLimit, 1f - bounds.top))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val contentWidth = (MeasureSpec.getSize(widthMeasureSpec) - body.paddingLeft - body.paddingRight)
            .coerceAtLeast(1)
        val maxHeight = minOf(frame.height(), displayHeightLimit)
        val contentHeight = (maxHeight - body.paddingTop - body.paddingBottom).coerceAtLeast(1)
        val layout = StaticLayout.Builder.obtain(body.text, 0, body.length(), body.paint, contentWidth)
            .setIncludePad(body.includeFontPadding)
            .setLineSpacing(body.lineSpacingExtra, body.lineSpacingMultiplier)
            .setBreakStrategy(body.breakStrategy)
            .setHyphenationFrequency(body.hyphenationFrequency)
            .setUseLineSpacingFromFallbacks(body.isFallbackLineSpacing)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setMaxLines(contentHeight / body.lineHeight.coerceAtLeast(1) + 2)
            .build()
        val lines = (0 until layout.lineCount).count { layout.getLineBottom(it) <= contentHeight }.coerceAtLeast(1)
        if (body.maxLines != lines) body.maxLines = lines
        val singleLine = layout.lineCount == 1 && layout.getEllipsisCount(0) == 0
        body.gravity = Gravity.TOP or if (singleLine) Gravity.CENTER_HORIZONTAL else Gravity.START
        val mode = if (edit == null) MeasureSpec.AT_MOST else MeasureSpec.EXACTLY
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, mode))
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (edit == null) return
        val right = width - handleInset
        val bottom = height - handleInset
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = context.dp(2).toFloat()
        canvas.drawRoundRect(1f, 1f, width - 1f, height - 1f, context.dp(14).toFloat(), context.dp(14).toFloat(), paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(right, height / 2f, context.dp(4).toFloat(), paint)
        canvas.drawCircle(width / 2f, bottom, context.dp(4).toFloat(), paint)
        canvas.drawCircle(right, bottom, context.dp(5).toFloat(), paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                if (edit == null) {
                    postDelayed(activateEdit, 1_000L)
                } else {
                    startFrame.set(frame)
                    val right = event.x >= width - minOf(handleTouch, width / 3)
                    val bottom = event.y >= height - minOf(handleTouch, height / 3)
                    gesture = when {
                        right && bottom -> Gesture.CORNER
                        right -> Gesture.WIDTH
                        bottom -> Gesture.HEIGHT
                        else -> Gesture.MOVE
                    }
                    parent.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - startX
                val dy = event.rawY - startY
                if (maxOf(abs(dx), abs(dy)) > slop) removeCallbacks(activateEdit)
                gesture?.let { adjust(it, dx.roundToInt(), dy.roundToInt()) }
            }
            MotionEvent.ACTION_UP -> {
                gesture?.let { adjust(it, (event.rawX - startX).roundToInt(), (event.rawY - startY).roundToInt()) }
                stopGesture()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> stopGesture()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        stopGesture()
        super.onDetachedFromWindow()
    }

    private fun requestEdit() {
        if (edit != null || !isShown) return
        onEdit()
        if (edit != null) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun stopGesture() {
        removeCallbacks(activateEdit)
        if (gesture != null) parent?.requestDisallowInterceptTouchEvent(false)
        gesture = null
    }

    private fun adjust(mode: Gesture, dx: Int, dy: Int) {
        val session = edit ?: return
        if (areaWidth <= 0 || areaHeight <= 0) return
        val minimumHeight = minOf(minHeight(), startFrame.height())
        if (mode == Gesture.MOVE) {
            fitFrame(startFrame.left + dx, startFrame.top + dy, startFrame.width(), startFrame.height(), minimumHeight)
        } else {
            val width = startFrame.width() + if (mode == Gesture.HEIGHT) 0 else dx
            val height = startFrame.height() + if (mode == Gesture.WIDTH) 0 else dy
            fitFrame(startFrame.left, startFrame.top, width.coerceAtMost(areaWidth - startFrame.left),
                height.coerceAtMost(areaHeight - startFrame.top), minimumHeight)
        }
        session.bounds = normalizedFrame()
        requestLayout()
    }

    private fun minWidth() = minOf(context.dp(108), areaWidth)

    private fun minHeight(): Int {
        val metrics = body.paint.fontMetricsInt
        return metrics.bottom - metrics.top + body.paddingTop + body.paddingBottom
    }

    private fun fitFrame(left: Int, top: Int, width: Int, height: Int, minimumHeight: Int = minHeight()) {
        val w = width.coerceIn(minWidth(), areaWidth)
        val h = height.coerceIn(minOf(minimumHeight, areaHeight), areaHeight)
        val x = left.coerceIn(0, areaWidth - w)
        val y = top.coerceIn(0, areaHeight - h)
        frame.set(x, y, x + w, y + h)
    }

    private fun normalizedFrame() = CaptionBounds(
        frame.left.toFloat() / areaWidth, frame.top.toFloat() / areaHeight,
        frame.width().toFloat() / areaWidth, frame.height().toFloat() / areaHeight,
    )

    private class EditSession(val initial: CaptionBounds, val heightLimit: Float, var bounds: CaptionBounds = initial)

    private enum class Gesture { MOVE, WIDTH, HEIGHT, CORNER }
}
