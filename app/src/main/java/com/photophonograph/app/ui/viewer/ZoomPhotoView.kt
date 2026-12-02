package com.photophonograph.app.ui.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.MotionEvent
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.hypot

internal class ZoomPhotoView(context: Context) : AppCompatImageView(context) {
    private val transform = Matrix()
    private var fitScale = 1f
    private var zoom = 1f
    private var imageLeft = 0f
    private var imageTop = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var focusX = 0f
    private var focusY = 0f
    private var pinchSpan = 0f

    init { scaleType = ScaleType.MATRIX }

    fun showPhoto(bitmap: Bitmap?) {
        setImageBitmap(bitmap)
        resetZoom()
    }

    fun resetZoom() {
        zoom = 1f
        val image = drawable ?: run {
            imageMatrix = null
            return
        }
        if (width == 0 || height == 0) return
        fitScale = minOf(width.toFloat() / image.intrinsicWidth, height.toFloat() / image.intrinsicHeight)
        applyTransform()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetZoom()
    }

    @SuppressLint("ClickableViewAccessibility") // Touch gestures only change the image viewport.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                if (zoom > 1f) parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                if (event.pointerCount == 2) trackPinch(event, 0, 1, resize = false)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 2) {
                    val remaining = if (event.actionIndex == 0) 1 else 0
                    lastX = event.getX(remaining)
                    lastY = event.getY(remaining)
                    pinchSpan = 0f
                } else if (event.actionIndex < 2) {
                    val remaining = if (event.actionIndex == 0) 1 else 0
                    trackPinch(event, remaining, 2, resize = false)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    trackPinch(event, 0, 1, resize = true)
                } else if (zoom > 1f) {
                    imageLeft += event.x - lastX
                    imageTop += event.y - lastY
                    applyTransform()
                    lastX = event.x
                    lastY = event.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pinchSpan = 0f
                parent.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun trackPinch(event: MotionEvent, first: Int, second: Int, resize: Boolean) {
        val x1 = event.getX(first)
        val y1 = event.getY(first)
        val x2 = event.getX(second)
        val y2 = event.getY(second)
        val span = hypot(x2 - x1, y2 - y1)
        val centerX = (x1 + x2) / 2f
        val centerY = (y1 + y2) / 2f
        // Follow the fingers down to fit size even below the platform detector's minimum span.
        if (resize && pinchSpan > 0f) {
            val nextZoom = (zoom * (span / pinchSpan)).coerceIn(1f, MAX_ZOOM)
            val change = nextZoom / zoom
            imageLeft = centerX - (focusX - imageLeft) * change
            imageTop = centerY - (focusY - imageTop) * change
            zoom = nextZoom
            applyTransform()
        }
        focusX = centerX
        focusY = centerY
        pinchSpan = span
    }

    private fun applyTransform() {
        val image = drawable ?: return
        val scale = fitScale * zoom
        imageLeft = clampOffset(imageLeft, width, image.intrinsicWidth * scale)
        imageTop = clampOffset(imageTop, height, image.intrinsicHeight * scale)
        transform.setScale(scale, scale)
        transform.postTranslate(imageLeft, imageTop)
        imageMatrix = transform
    }

    private fun clampOffset(offset: Float, viewport: Int, imageSize: Float): Float {
        val space = viewport - imageSize
        return if (space >= 0f) space / 2 else offset.coerceIn(space, 0f)
    }

    companion object { private const val MAX_ZOOM = 5f }
}
