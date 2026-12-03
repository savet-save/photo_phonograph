package com.photophonograph.app.ui.viewer

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.photophonograph.app.R
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.rounded
import kotlin.math.abs
import kotlin.math.roundToInt

internal class FastForward(
    val startPosition: Long,
    val wasPlaying: Boolean,
    private val startTime: Long,
    private val rate: Float,
    val accelerating: Boolean,
) {
    fun preview(now: Long, duration: Long): Long =
        (startPosition + ((now - startTime) * rate.toDouble()).toLong()).coerceAtMost(duration)
}

internal class FloatingPlayback(context: Context) : FrameLayout(context) {
    private val narrowWidth = context.dp(112)
    private val wideWidth = context.dp(240)
    private val iconWidth = context.dp(52)
    private val elapsedColor = ContextCompat.getColor(context, R.color.playback_elapsed)
    private val foregroundColor = ContextCompat.getColor(context, R.color.playback_foreground)
    private val transparent = ColorStateList.valueOf(ContextCompat.getColor(context, android.R.color.transparent))
    private var expanded = false
    private var playingIcon = false
    private var animation: ValueAnimator? = null

    val button = MaterialButton(context).apply {
        id = R.id.photo_playback
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        insetTop = 0
        insetBottom = 0
        cornerRadius = context.dp(28)
        maxLines = 1
        gravity = Gravity.CENTER
        setPaddingRelative(0, 0, 0, 0)
        iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        iconSize = context.dp(24)
        iconTint = ColorStateList.valueOf(foregroundColor)
        backgroundTintList = transparent
        rippleColor = transparent
        stateListAnimator = null
        elevation = 0f
        setIconResource(R.drawable.ic_play)
    }

    val timeline = SeekBar(context).apply {
        max = 1000
        contentDescription = "播放进度"
        layoutDirection = LAYOUT_DIRECTION_LTR
        progressTintList = ColorStateList.valueOf(elapsedColor)
        progressBackgroundTintList = ContextCompat.getColorStateList(context, R.color.playback_track_background)
        thumbTintList = ColorStateList.valueOf(foregroundColor)
        isVisible = false
    }
    val pausedTime = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextColor(elapsedColor)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }

    init {
        background = context.rounded(ContextCompat.getColor(context, R.color.playback_background), 28)
        elevation = context.dp(6).toFloat()
        addView(timeline, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(52)).apply {
            leftMargin = iconWidth
            rightMargin = context.dp(12)
        })
        addView(pausedTime, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(22), Gravity.BOTTOM).apply {
            leftMargin = iconWidth
            rightMargin = context.dp(12)
        })
        addView(button, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(52), Gravity.LEFT))
    }

    fun render(playing: Boolean, expanded: Boolean, time: String, hasProgress: Boolean, fraction: Float) {
        if (this.expanded != expanded) {
            this.expanded = expanded
            button.layoutParams = button.layoutParams.apply {
                width = if (expanded) iconWidth else LayoutParams.MATCH_PARENT
            }
            animateWidth()
        }
        if (playingIcon != playing) {
            playingIcon = playing
            button.setIconResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        }
        timeline.isVisible = expanded
        val paused = expanded && !playing
        val trackHeight = context.dp(if (paused) 30 else 52)
        if (timeline.layoutParams.height != trackHeight) {
            timeline.layoutParams = timeline.layoutParams.apply { height = trackHeight }
        }
        pausedTime.isVisible = paused
        if (paused && pausedTime.text != time) pausedTime.text = time
        pausedTime.setTextColor(if (hasProgress) elapsedColor else foregroundColor)
        val text = if (expanded) "" else time
        if (button.text.toString() != text) button.text = text
        val description = if (playing) "暂停" else "播放 $time"
        if (button.contentDescription != description) button.contentDescription = description
        button.setTextColor(if (hasProgress) elapsedColor else foregroundColor)
        timeline.progress = (fraction.coerceIn(0f, 1f) * timeline.max).roundToInt()
    }

    private fun targetWidth(available: Int): Int {
        // Reserve space on both sides to keep the centered control clear of the record button.
        val limit = (available - context.dp(152)).coerceAtLeast(narrowWidth)
        return minOf(if (expanded) wideWidth else narrowWidth, limit, available)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (parent as? View)?.width?.takeIf { it > 0 }
            ?: MeasureSpec.getSize(widthMeasureSpec)
        val requested = animation?.takeIf { it.isRunning }?.animatedValue as? Int ?: targetWidth(available)
        val width = minOf(requested, MeasureSpec.getSize(widthMeasureSpec))
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    private fun animateWidth() {
        val from = width
        animation?.cancel()
        val available = (parent as? View)?.width ?: 0
        if (from <= 0 || available <= 0) {
            requestLayout()
            return
        }
        animation = ValueAnimator.ofInt(from, targetWidth(available)).apply {
            duration = 250
            interpolator = DecelerateInterpolator()
            addUpdateListener { requestLayout() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animation?.cancel()
        animation = null
        super.onDetachedFromWindow()
    }

    fun setSeekListener(seek: (Float) -> Unit) {
        timeline.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) seek(progress.toFloat() / bar.max)
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        timeline.setTapAndHoldListener(onTap = { x ->
            val trackWidth = timeline.width - timeline.paddingLeft - timeline.paddingRight
            if (trackWidth > 0) seek(((x - timeline.paddingLeft) / trackWidth).coerceIn(0f, 1f))
        })
    }

    fun setFastForwardListener(start: () -> Boolean, finish: (Boolean) -> Unit) {
        button.setTapAndHoldListener(onTap = { button.performClick() }, start = start, finish = finish)
    }

    private fun View.setTapAndHoldListener(
        onTap: (Float) -> Unit,
        start: (() -> Boolean)? = null,
        finish: (Boolean) -> Unit = {},
    ) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var x = 0f
        var y = 0f
        var moved = false
        var holding = false
        var held = false
        val hold = Runnable {
            held = true
            holding = start?.invoke() == true
        }
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = event.rawX
                    y = event.rawY
                    moved = false
                    holding = false
                    held = false
                    view.isPressed = true
                    if (start != null) view.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                    view.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> if (maxOf(abs(event.rawX - x), abs(event.rawY - y)) > slop) {
                    moved = true
                    view.removeCallbacks(hold)
                    view.isPressed = false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    view.removeCallbacks(hold)
                    view.isPressed = false
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    val released = event.actionMasked == MotionEvent.ACTION_UP
                    if (holding) finish(released)
                    else if (released && !moved && !held && view.isEnabled) onTap(event.x)
                    holding = false
                    moved = true
                }
            }
            true
        }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { view.removeCallbacks(hold) }
        })
    }
}
