package com.photophonograph.app.ui.viewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.transition.Transition
import android.transition.TransitionValues
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView

internal class PhotoTransition : Transition() {
    override fun captureStartValues(values: TransitionValues) = capture(values)
    override fun captureEndValues(values: TransitionValues) = capture(values)

    override fun getTransitionProperties() = arrayOf(IMAGE, CLIP)

    private fun capture(values: TransitionValues) {
        val view = values.view as? ImageView ?: return
        val drawable = view.drawable as? BitmapDrawable ?: return
        if (view.width == 0 || view.height == 0 || drawable.bounds.isEmpty) return
        val location = IntArray(2).also(view::getLocationOnScreen)
        val x = location[0].toFloat()
        val y = location[1].toFloat()
        val visible = Rect()
        if (!view.getLocalVisibleRect(visible)) return
        val image = RectF(drawable.bounds).apply {
            view.imageMatrix.mapRect(this)
            offset(x + view.paddingLeft, y + view.paddingTop)
        }
        val clip = RectF(visible).apply { offset(x, y) }
        if (!clip.intersect(image)) return
        values.values[BITMAP] = drawable.bitmap
        values.values[IMAGE] = image
        values.values[CLIP] = clip
    }

    override fun createAnimator(root: ViewGroup, start: TransitionValues?, end: TransitionValues?): Animator? {
        val from = start ?: return null
        val to = end ?: return null
        val enteringViewer = to.view is ZoomPhotoView
        val bitmap = sequenceOf(to, from)
            .mapNotNull { it.values[BITMAP] as? Bitmap }
            .maxByOrNull { it.width.toLong() * it.height } ?: return null
        val rootLocation = IntArray(2).also(root::getLocationOnScreen)
        fun relative(values: TransitionValues, key: String): RectF? =
            (values.values[key] as? RectF)?.let { RectF(it).apply {
                offset(-rootLocation[0].toFloat(), -rootLocation[1].toFloat())
            } }
        val startClip = relative(from, CLIP) ?: return null
        val endClip = relative(to, CLIP) ?: return null
        fun imageBounds(values: TransitionValues, clip: RectF): RectF? {
            val isDetail = values.view is ZoomPhotoView
            val bounds = if (isDetail) relative(values, IMAGE) ?: return null else clip
            val widthScale = bounds.width() / bitmap.width
            val heightScale = bounds.height() / bitmap.height
            val scale = if (isDetail) minOf(widthScale, heightScale) else maxOf(widthScale, heightScale)
            val halfWidth = bitmap.width * scale / 2f
            val halfHeight = bitmap.height * scale / 2f
            return RectF(bounds.centerX() - halfWidth, bounds.centerY() - halfHeight,
                bounds.centerX() + halfWidth, bounds.centerY() + halfHeight)
        }
        val startImage = imageBounds(from, startClip) ?: return null
        val endImage = imageBounds(to, endClip) ?: return null
        val image = RectF(startImage)
        val clip = RectF(startClip)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (enteringViewer) paint.alpha = 0
        val overlay = object : Drawable() {
            override fun draw(canvas: Canvas) {
                val save = canvas.save()
                canvas.clipRect(clip)
                canvas.drawBitmap(bitmap, null, image, paint)
                canvas.restoreToCount(save)
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Required by Drawable")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }.apply { setBounds(0, 0, root.width, root.height) }

        return ValueAnimator.ofFloat(0f, 1f).apply {
            addUpdateListener {
                val fraction = it.animatedFraction
                interpolate(image, startImage, endImage, fraction)
                interpolate(clip, startClip, endClip, fraction)
                if (enteringViewer) {
                    val opacity = (it.currentPlayTime.toFloat() / it.duration.coerceAtLeast(1)).coerceIn(0f, 1f)
                    paint.alpha = (255 * opacity).toInt()
                }
                overlay.invalidateSelf()
            }
            addListener(object : AnimatorListenerAdapter() {
                private val images = listOf(from.view, to.view).distinct()
                private val alphas = images.map(View::getAlpha)

                override fun onAnimationStart(animation: Animator) {
                    images.forEach { it.alpha = 0f }
                    root.overlay.add(overlay)
                }

                override fun onAnimationEnd(animation: Animator) {
                    root.overlay.remove(overlay)
                    images.zip(alphas).forEach { (view, alpha) -> view.alpha = alpha }
                }
            })
        }
    }

    private fun interpolate(out: RectF, from: RectF, to: RectF, fraction: Float) {
        fun lerp(start: Float, end: Float) = start + (end - start) * fraction
        out.set(lerp(from.left, to.left), lerp(from.top, to.top),
            lerp(from.right, to.right), lerp(from.bottom, to.bottom))
    }

    private companion object {
        const val IMAGE = "photo:imageBounds"
        const val CLIP = "photo:viewportBounds"
        const val BITMAP = "photo:bitmap"
    }
}
