package com.photophonograph.app.ui.camera

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.widget.TooltipCompat
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.ui.common.accentColor
import com.photophonograph.app.ui.common.accentContainer
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.iconButton
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.rounded
import java.io.IOException
import java.util.concurrent.TimeUnit

class CameraActivity : ComponentActivity() {
    private enum class FlashMode(val mode: Int, val icon: Int, val description: Int) {
        OFF(ImageCapture.FLASH_MODE_OFF, R.drawable.ic_flash_off, R.string.camera_flash_off),
        AUTO(ImageCapture.FLASH_MODE_AUTO, R.drawable.ic_flash_auto, R.string.camera_flash_auto),
        ON(ImageCapture.FLASH_MODE_ON, R.drawable.ic_flash_on, R.string.camera_flash_on),
    }

    private var boundCamera: Camera? = null
    private var capture: ImageCapture? = null
    private var flashMode = FlashMode.OFF
    private var focusRequest = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        flashMode = FlashMode.entries.find { it.name == savedInstanceState?.getString("flashMode") } ?: FlashMode.OFF
        val content = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val preview = PreviewView(this).apply { contentDescription = getString(R.string.camera_preview) }
        content.addView(preview, FrameLayout.LayoutParams(-1, -1))

        val focusRing = View(this).apply {
            isVisible = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        content.addView(focusRing, FrameLayout.LayoutParams(dp(54), dp(54)))
        val controls = FrameLayout(this)
        content.addView(controls, FrameLayout.LayoutParams(-1, -1))

        val status = label(getString(R.string.camera_opening), 14f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = rounded(0xB3000000.toInt(), 18)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        controls.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(72)
        })

        val back = cameraButton(R.drawable.ic_back, R.string.back, 0xB3000000.toInt()) { finish() }
        controls.addView(back, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = dp(16)
            topMargin = dp(16)
        })
        val flash = cameraButton(flashMode.icon, flashMode.description, 0xB3000000.toInt()) {
            flashMode = FlashMode.entries[(flashMode.ordinal + 1) % FlashMode.entries.size]
            capture?.flashMode = flashMode.mode
            updateFlashButton(it)
        }.apply {
            updateFlashButton(this)
            isVisible = false
        }
        controls.addView(flash, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.RIGHT).apply {
            rightMargin = dp(16)
            topMargin = dp(16)
        })
        val take = cameraButton(R.drawable.ic_camera_shutter, R.string.capture, accentColor) {
            capturePhoto(preview, it, flash, status)
        }.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isEnabled = false
        }
        controls.addView(take, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(20)
        })

        ViewCompat.setOnApplyWindowInsetsListener(controls) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.mandatorySystemGestures())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(content)
        hideSystemBars()
        setupTapToFocus(preview, focusRing, take)

        val executor = ContextCompat.getMainExecutor(this)
        val provider = ProcessCameraProvider.getInstance(this)
        provider.addListener({
            if (isDestroyed || isFinishing) return@addListener
            try {
                val cameraProvider = provider.get()
                val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                val cameraPreview = Preview.Builder().build().apply { setSurfaceProvider(preview.surfaceProvider) }
                val photo = ImageCapture.Builder().build()
                val camera = cameraProvider.bindToLifecycle(this, selector, cameraPreview, photo)
                boundCamera = camera
                capture = photo
                flash.isVisible = camera.cameraInfo.hasFlashUnit()
                if (flash.isVisible) photo.flashMode = flashMode.mode
                status.isVisible = false
                take.isEnabled = true
            } catch (error: Exception) {
                android.util.Log.e("PhotoPhonograph", "Camera initialization failed", error)
                status.setText(R.string.camera_unavailable)
            }
        }, executor)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("flashMode", flashMode.name)
        super.onSaveInstanceState(outState)
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun cameraButton(icon: Int, description: Int, color: Int, click: (ImageButton) -> Unit): ImageButton {
        val name = getString(description)
        return iconButton(icon, name, Color.WHITE, color) {}.apply {
            val fill = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), fill, null)
            TooltipCompat.setTooltipText(this, name)
            setOnClickListener { click(this) }
        }
    }

    private fun updateFlashButton(button: ImageButton) {
        val description = getString(flashMode.description)
        button.setImageResource(flashMode.icon)
        button.contentDescription = description
        TooltipCompat.setTooltipText(button, description)
        button.imageTintList = ColorStateList.valueOf(if (flashMode == FlashMode.OFF) Color.WHITE else accentContainer)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupTapToFocus(preview: PreviewView, ring: View, take: ImageButton) {
        val gesture = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true

            override fun onSingleTapUp(event: MotionEvent): Boolean {
                if (take.isEnabled) focusAt(preview, ring, event.x, event.y)
                return true
            }
        })
        preview.setOnTouchListener { _, event -> gesture.onTouchEvent(event) }
    }

    private fun focusAt(preview: PreviewView, ring: View, x: Float, y: Float) {
        val camera = boundCamera ?: return
        if (preview.previewStreamState.value != PreviewView.StreamState.STREAMING) return
        val point = preview.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        if (!camera.cameraInfo.isFocusMeteringSupported(action)) return

        val request = ++focusRequest
        ring.x = x - dp(27)
        ring.y = y - dp(27)
        ring.background = focusOutline(Color.WHITE)
        ring.isVisible = true
        val result = camera.cameraControl.startFocusAndMetering(action)
        result.addListener({
            if (request == focusRequest && !isDestroyed && !isFinishing) {
                if (runCatching { result.get().isFocusSuccessful }.getOrDefault(false)) {
                    ring.background = focusOutline(accentContainer)
                }
                ring.postDelayed({ if (request == focusRequest) ring.isVisible = false }, 650)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun focusOutline(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(Color.TRANSPARENT)
        setStroke(dp(2), color)
    }

    private fun capturePhoto(preview: PreviewView, button: ImageButton, flash: ImageButton, status: TextView) {
        val imageCapture = capture ?: return
        val cache = (application as PhotoApp).cache
        val file = try {
            cache.captureFile()
        } catch (_: IOException) {
            status.setText(R.string.camera_storage_full)
            status.isVisible = true
            return
        }
        button.isEnabled = false
        flash.isEnabled = false
        status.setText(R.string.capturing)
        status.isVisible = true
        preview.display?.let { imageCapture.targetRotation = it.rotation }
        val capturedAt = System.currentTimeMillis()
        imageCapture.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    if (isDestroyed || isFinishing) {
                        cache.discard(file)
                        return
                    }
                    setResult(RESULT_OK, Intent().putExtra(PHOTO_PATH, file.absolutePath)
                        .putExtra(PHOTO_TAKEN_AT, capturedAt))
                    finish()
                }

                override fun onError(error: ImageCaptureException) {
                    cache.discard(file)
                    status.setText(R.string.capture_failed)
                    button.isEnabled = true
                    flash.isEnabled = true
                }
            })
    }

    companion object {
        internal const val PHOTO_PATH = "photo_path"
        internal const val PHOTO_TAKEN_AT = "photo_taken_at"
    }
}
