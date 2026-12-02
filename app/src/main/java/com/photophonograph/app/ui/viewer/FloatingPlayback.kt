package com.photophonograph.app.ui.viewer

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import com.google.android.material.button.MaterialButton
import com.photophonograph.app.R
import com.photophonograph.app.ui.common.accentColor
import com.photophonograph.app.ui.common.dp
import kotlin.math.abs
import kotlin.math.roundToLong

internal enum class PlaybackDirection { HORIZONTAL, FORWARD, REWIND }

internal class PlaybackDrag(
    val direction: PlaybackDirection,
    val startPosition: Long,
    val wasPlaying: Boolean,
    private val duration: Long,
    private val startTime: Long,
    private val rate: Float,
    private val horizontalSpan: Float,
) {
    var distance = 0f
    var accelerating = false

    fun preview(now: Long): Long {
        val elapsed = (now - startTime) * rate.toDouble()
        val delta = when (direction) {
            PlaybackDirection.HORIZONTAL -> distance / horizontalSpan.toDouble() * duration
            PlaybackDirection.FORWARD -> elapsed
            PlaybackDirection.REWIND -> -elapsed
        }
        return (startPosition + delta.roundToLong()).coerceIn(0, duration)
    }
}

internal class FloatingPlayback(context: Context) : FrameLayout(context) {
    private val ringInset = context.dp(2).toFloat()
    private val ring = Path()
    private val segment = Path()
    private val measure = PathMeasure()
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
        strokeCap = Paint.Cap.ROUND
    }
    var progress: Float? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    val button = MaterialButton(context).apply {
        id = R.id.photo_playback
        text = "播放"
        isAllCaps = false
        minWidth = context.dp(112)
        minimumWidth = minWidth
        insetTop = 0
        insetBottom = 0
        cornerRadius = context.dp(28)
        maxLines = 1
        gravity = Gravity.CENTER
        setPaddingRelative(context.dp(14), 0, context.dp(14), 0)
        setTextColor(Color.WHITE)
        backgroundTintList = ColorStateList.valueOf(accentColor)
    }

    init {
        setWillNotDraw(false)
        val gap = context.dp(6)
        setPadding(gap, gap, gap, gap)
        addView(button, LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(52)))
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        val right = width - ringInset
        val bottom = height - ringInset
        val radius = height / 2f - ringInset
        if (radius <= 0f || width <= height) return
        // Begin at top center and trace clockwise along the outside of the button.
        ring.rewind()
        ring.moveTo(width / 2f, ringInset)
        ring.arcTo(right - 2 * radius, ringInset, right, bottom, -90f, 180f, false)
        ring.arcTo(ringInset, ringInset, ringInset + 2 * radius, bottom, 90f, 180f, false)
        ring.close()
        measure.setPath(ring, true)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val fraction = progress ?: return
        ringPaint.color = 0x9979A89A.toInt()
        canvas.drawPath(ring, ringPaint)
        segment.rewind()
        if (measure.getSegment(0f, fraction * measure.length, segment, true)) {
            ringPaint.color = 0xFFC0FFDD.toInt()
            canvas.drawPath(segment, ringPaint)
        }
    }

    fun setDragListener(
        onStart: (PlaybackDirection) -> Unit,
        onMove: (Float) -> Unit,
        onEnd: (Boolean) -> Unit,
    ) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var direction: PlaybackDirection? = null
        var tracking = false

        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!button.isEnabled) return@setOnTouchListener false
                    startX = event.rawX
                    startY = event.rawY
                    direction = null
                    tracking = true
                    view.isPressed = true
                    view.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> if (tracking) {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (direction == null && maxOf(abs(dx), abs(dy)) > slop) {
                        val detected = when {
                            abs(dx) >= abs(dy) -> PlaybackDirection.HORIZONTAL
                            dy < 0 -> PlaybackDirection.FORWARD
                            else -> PlaybackDirection.REWIND
                        }
                        direction = detected
                        onStart(detected)
                    }
                    if (direction != null) onMove(dx)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> if (tracking) {
                    tracking = false
                    view.isPressed = false
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    val released = event.actionMasked == MotionEvent.ACTION_UP
                    if (direction != null) {
                        if (released) onMove(event.rawX - startX)
                        onEnd(released)
                    } else if (released && SystemClock.uptimeMillis() - event.downTime < ViewConfiguration.getLongPressTimeout()) {
                        view.performClick()
                    }
                }
            }
            true
        }
    }
}
