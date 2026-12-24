package com.photophonograph.app.ui.camera

import android.annotation.SuppressLint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

@SuppressLint("ClickableViewAccessibility")
internal fun View.setCameraPreviewGestures(focus: (Float, Float) -> Unit, zoom: (Float) -> Unit) {
    var usedMultiplePointers = false
    val tap = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (!usedMultiplePointers) focus(event.x, event.y)
            return true
        }
    })
    val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom(detector.scaleFactor)
            return true
        }
    }).apply {
        isQuickScaleEnabled = false
        isStylusScaleEnabled = false
    }

    setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> usedMultiplePointers = false
            MotionEvent.ACTION_POINTER_DOWN -> usedMultiplePointers = true
        }
        scale.onTouchEvent(event)
        tap.onTouchEvent(event)
        true
    }
}
