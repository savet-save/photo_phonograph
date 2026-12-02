package com.photophonograph.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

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
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            focusX = detector.focusX
            focusY = detector.focusY
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val nextZoom = (zoom * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
            val change = nextZoom / zoom
            imageLeft = detector.focusX - (focusX - imageLeft) * change
            imageTop = detector.focusY - (focusY - imageTop) * change
            focusX = detector.focusX
            focusY = detector.focusY
            zoom = nextZoom
            applyTransform()
            return true
        }
    }).apply { isQuickScaleEnabled = false }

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
            MotionEvent.ACTION_POINTER_DOWN -> parent.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (event.actionIndex == 0) 1 else 0
                lastX = event.getX(remaining)
                lastY = event.getY(remaining)
            }
        }
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && zoom > 1f) {
                    imageLeft += event.x - lastX
                    imageTop += event.y - lastY
                    applyTransform()
                    lastX = event.x
                    lastY = event.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent.requestDisallowInterceptTouchEvent(false)
        }
        return true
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
