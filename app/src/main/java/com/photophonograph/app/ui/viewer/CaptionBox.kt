package com.photophonograph.app.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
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
import com.photophonograph.app.data.photo.CaptionTransform
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.rounded
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

internal class CaptionBox(context: Context) : FrameLayout(context) {
    var onEdit: () -> Unit = {}
    var onClearSelection: () -> Unit = {}
    var onChange: (CaptionBounds) -> Unit = {}
    var selectedForEdit = false
        set(value) {
            field = value
            translationZ = if (value) context.dp(2).toFloat() else 0f
            invalidate()
        }

    private val body = context.label("", 16f, Color.WHITE).apply {
        setLineSpacing(context.dp(4).toFloat(), 1.16f)
        setPadding(context.dp(15), context.dp(10), context.dp(15), context.dp(10))
        ellipsize = TextUtils.TruncateAt.END
    }
    private val frame = Rect()
    private val startFrame = Rect()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC0FFDD.toInt() }
    private val playbackOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFC0FFDD.toInt()
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
        pathEffect = DashPathEffect(floatArrayOf(context.dp(7).toFloat(), context.dp(5).toFloat()), 0f)
    }
    private val gutter = context.dp(8)
    private val handleInset = context.dp(8).toFloat()
    private val handleTouch = context.dp(28)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val doubleTapSlop = ViewConfiguration.get(context).scaledDoubleTapSlop
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private val activateEdit = Runnable { requestEdit() }
    private var savedBounds: CaptionBounds? = null
    private var captionsEnabled = false
    private var areaWidth = 0
    var areaHeight = 0
        private set
    private var placedTop: Int? = null
    private var displayHeightLimit = Int.MAX_VALUE
    private var initialBounds: CaptionBounds? = null
    private var initialTransform: CaptionTransform? = null
    var draft: CaptionBounds? = null
        set(value) {
            field = value
            requestLayout()
        }
    var deleted = false
    private var moved = false
    private var startBounds: CaptionBounds? = null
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
        placedTop = null
        limitDisplayHeight(Int.MAX_VALUE)
        areaWidth = width - 2 * gutter
        areaHeight = height - gutter - context.dp(76)
        isVisible = !deleted && bitmap != null && captionsEnabled && body.text.isNotBlank() && areaWidth > 0 && areaHeight > 0
        if (!isVisible || bitmap == null) return
        val stored = draft ?: savedBounds
        rotation = stored?.rotation ?: 0f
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
                minimumHeight = if (draft == null) minHeight() else 1)
        }
        if (frame.height() != previousHeight) forceLayout()
        (layoutParams as LayoutParams).apply {
            this.width = frame.width()
            this.height = if (draft == null) -2 else frame.height()
            leftMargin = frame.left + gutter
            topMargin = frame.top + gutter
        }
    }

    fun limitDisplayHeight(height: Int) {
        if (height == displayHeightLimit) return
        displayHeightLimit = height
        forceLayout()
    }

    private fun transform() = CaptionTransform.fit(rotation, frame.left.toFloat(), frame.top.toFloat(),
        measuredWidth.toFloat(), measuredHeight.toFloat(), areaWidth.toFloat(), minOf(areaHeight, displayHeightLimit).toFloat())

    // Collision detection and stacking use the displayed footprint, including the rotated corners.
    fun measuredFrame(): Rect {
        if (rotation == 0f) return Rect(frame.left, frame.top, frame.right, frame.top + measuredHeight)
        val fit = transform()
        val left = (frame.exactCenterX() + fit.dx - fit.width / 2f).roundToInt()
        val top = (frame.top + measuredHeight / 2f + fit.dy - fit.height / 2f).roundToInt()
        return Rect(left, top, left + fit.width.roundToInt(), top + fit.height.roundToInt())
    }

    fun positionAt(top: Int) {
        val y = (frame.top + top - measuredFrame().top).coerceIn(0, areaHeight - measuredHeight)
        frame.offsetTo(frame.left, y)
        (layoutParams as LayoutParams).topMargin = y + gutter
        placedTop = top
    }

    fun fitRotation() {
        // Keep the multi-caption layout stable on entry, selection changes and undo.
        val fit = if (draft != null && draft == initialBounds) checkNotNull(initialTransform) else transform()
        translationX = fit.dx
        translationY = placedTop?.let { it - frame.top + (fit.height - height) / 2f } ?: fit.dy
        scaleX = fit.scale
        scaleY = fit.scale
    }

    fun beginEdit(): CaptionBounds {
        val rect = Rect(frame.left, frame.top, frame.right, frame.top + height)
        val bounds = normalizedFrame(rect)
        initialBounds = bounds
        initialTransform = transform().copy(dx = translationX, dy = translationY)
        draft = bounds
        return bounds
    }

    fun endEdit() {
        onChange = {}
        selectedForEdit = false
        deleted = false
        initialBounds = null
        initialTransform = null
        draft = null
        stopGesture()
    }

    fun heightLimit() = frame.height().toFloat() / areaHeight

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
        val mode = if (draft == null) MeasureSpec.AT_MOST else MeasureSpec.EXACTLY
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, mode))
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!selectedForEdit) {
            if (isSelected && draft == null) {
                val inset = playbackOutline.strokeWidth
                val radius = context.dp(14) - inset
                canvas.drawRoundRect(inset, inset, width - inset, height - inset, radius, radius, playbackOutline)
            }
            return
        }
        val right = width - handleInset
        val bottom = height - handleInset
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = context.dp(2).toFloat()
        canvas.drawRoundRect(1f, 1f, width - 1f, height - 1f, context.dp(14).toFloat(), context.dp(14).toFloat(), paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(right, height / 2f, context.dp(4).toFloat(), paint)
        canvas.drawCircle(width / 2f, bottom, context.dp(4).toFloat(), paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                moved = false
                if (draft == null) {
                    postDelayed(activateEdit, 1_000L)
                } else {
                    if (!selectedForEdit) requestEdit()
                    startFrame.set(frame)
                    startBounds = draft
                    val right = event.x >= width - minOf(handleTouch, width / 3)
                    val bottom = event.y >= height - minOf(handleTouch, height / 3)
                    gesture = when {
                        right -> Gesture.WIDTH
                        bottom -> Gesture.HEIGHT
                        else -> Gesture.MOVE
                    }
                    parent.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val dx = event.rawX - startX
                val dy = event.rawY - startY
                if (maxOf(abs(dx), abs(dy)) > slop) {
                    moved = true
                    removeCallbacks(activateEdit)
                }
                if (moved) gesture?.let { adjust(it, dx, dy) }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (gesture != null && moved) draft?.let(onChange)
                    if (draft == null && !moved && isClickable) tap(event)
                    stopGesture()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                moved = true
                startBounds?.let { draft = it }
                stopGesture()
            }
        }
        return true
    }

    private fun tap(event: MotionEvent) {
        val nearLastTap = maxOf(abs(startX - lastTapX), abs(startY - lastTapY)) <= doubleTapSlop
        if (isSelected && nearLastTap && event.eventTime - lastTapTime <= ViewConfiguration.getDoubleTapTimeout()) {
            lastTapTime = 0L
            onClearSelection()
        } else {
            lastTapTime = event.eventTime
            lastTapX = startX
            lastTapY = startY
            performClick()
        }
    }

    override fun onDetachedFromWindow() {
        lastTapTime = 0L
        stopGesture()
        super.onDetachedFromWindow()
    }

    private fun requestEdit() {
        if (selectedForEdit || !isShown) return
        val entering = draft == null
        onEdit()
        if (entering && selectedForEdit) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun stopGesture() {
        removeCallbacks(activateEdit)
        if (gesture != null) parent?.requestDisallowInterceptTouchEvent(false)
        gesture = null
        startBounds = null
    }

    private fun adjust(mode: Gesture, dx: Float, dy: Float) {
        if (areaWidth <= 0 || areaHeight <= 0) return
        val minimumHeight = minOf(minHeight(), startFrame.height())
        if (mode == Gesture.MOVE) {
            fitFrame(startFrame.left + dx.roundToInt(), startFrame.top + dy.roundToInt(),
                startFrame.width(), startFrame.height(), minimumHeight)
        } else {
            // Project screen motion onto the rotated edges.
            val angle = Math.toRadians(rotation.toDouble())
            val c = cos(angle)
            val s = sin(angle)
            val dw = if (mode == Gesture.WIDTH) ((dx * c + dy * s) / scaleX).roundToInt() else 0
            val dh = if (mode == Gesture.HEIGHT) ((dy * c - dx * s) / scaleY).roundToInt() else 0
            val w = (startFrame.width() + dw).coerceIn(minWidth(), areaWidth)
            val h = (startFrame.height() + dh).coerceIn(minimumHeight, areaHeight)
            val shiftX = ((w - startFrame.width()) * (c - 1) - (h - startFrame.height()) * s) / 2
            val shiftY = ((w - startFrame.width()) * s + (h - startFrame.height()) * (c - 1)) / 2
            fitFrame(startFrame.left + shiftX.roundToInt(), startFrame.top + shiftY.roundToInt(),
                w, h, minimumHeight)
        }
        draft = normalizedFrame(frame)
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

    private fun normalizedFrame(frame: Rect) = CaptionBounds(
        frame.left.toFloat() / areaWidth, frame.top.toFloat() / areaHeight,
        frame.width().toFloat() / areaWidth, frame.height().toFloat() / areaHeight, rotation,
    )

    private enum class Gesture { MOVE, WIDTH, HEIGHT }
}
