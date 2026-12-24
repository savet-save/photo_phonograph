package com.photophonograph.app.ui.camera

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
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
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.ui.common.accentColor
import com.photophonograph.app.ui.common.accentContainer
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.iconButton
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.rounded
import java.io.IOException
import java.text.NumberFormat
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
        val zoomControls = LinearLayout(this).apply {
            isVisible = false
            background = rounded(0xB3000000.toInt(), 24)
        }
        val zoomReadout = label("", 14f, Color.WHITE, bold = true).apply {
            isVisible = false
            gravity = Gravity.CENTER
            background = rounded(0xB3000000.toInt(), 16)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        val zoomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(zoomReadout, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
            addView(zoomControls, LinearLayout.LayoutParams(-2, -2))
        }
        val take = cameraButton(R.drawable.ic_camera_shutter, R.string.capture, accentColor) {
            capturePhoto(preview, it, flash, status, zoomControls)
        }.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isEnabled = false
        }
        controls.addView(take, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(20)
        })
        controls.addView(zoomPanel, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(104)
        })

        ViewCompat.setOnApplyWindowInsetsListener(controls) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.mandatorySystemGestures())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(content)
        hideSystemBars()
        preview.setCameraPreviewGestures(
            focus = { x, y -> if (take.isEnabled) focusAt(preview, focusRing, x, y) },
            zoom = { factor -> if (take.isEnabled) changeZoom { it * factor } },
        )
        var zoomToRestore = savedInstanceState?.getFloat("zoomRatio", Float.NaN)?.takeIf { it.isFinite() }
        if (zoomToRestore != null) {
            preview.previewStreamState.observe(this) { state ->
                val ratio = zoomToRestore ?: return@observe
                if (state == PreviewView.StreamState.STREAMING) {
                    changeZoom { ratio }
                    zoomToRestore = null
                }
            }
        }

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
                setupZoomControls(camera, zoomControls, zoomReadout, take)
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
        boundCamera?.cameraInfo?.zoomState?.value?.let { outState.putFloat("zoomRatio", it.zoomRatio) }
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

    private fun setupZoomControls(camera: Camera, controls: LinearLayout, readout: TextView, take: ImageButton) {
        val numberFormat = NumberFormat.getNumberInstance(resources.configuration.locales[0]).apply {
            maximumFractionDigits = 2
        }
        var buttons = emptyMap<Float, MaterialButton>()
        var previousRatio: Float? = null
        var hideReadout: Job? = null
        camera.cameraInfo.zoomState.observe(this) { state ->
            val ratios = cameraZoomPresets(state.minZoomRatio, state.maxZoomRatio)
            if (buttons.keys.toList() != ratios) {
                controls.removeAllViews()
                buttons = ratios.associateWith { ratio ->
                    zoomButton(numberFormat.format(ratio.toDouble())) {
                        if (take.isEnabled) changeZoom { ratio }
                    }.also {
                        it.isEnabled = take.isEnabled
                        controls.addView(it)
                    }
                }
                controls.isVisible = ratios.isNotEmpty()
            }
            val selected = selectedCameraZoomPreset(ratios, state.zoomRatio)
            buttons.forEach { (ratio, button) -> button.isSelected = ratio == selected }
            if (previousRatio != null && state.zoomRatio != previousRatio) {
                val formattedRatio = numberFormat.format(state.zoomRatio.toDouble())
                val text = getString(R.string.camera_zoom_ratio, formattedRatio)
                if (readout.text != text) {
                    readout.text = text
                    readout.contentDescription = getString(R.string.camera_zoom_current, formattedRatio)
                }
                readout.isVisible = true
                hideReadout?.cancel()
                hideReadout = lifecycleScope.launch {
                    delay(3_000)
                    readout.isVisible = false
                }
            }
            previousRatio = state.zoomRatio
        }
    }

    private fun zoomButton(formattedRatio: String, click: () -> Unit) = MaterialButton(this).apply {
        text = getString(R.string.camera_zoom_ratio, formattedRatio)
        contentDescription = getString(R.string.camera_zoom_to, formattedRatio)
        isAllCaps = false
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(48)
        minimumHeight = dp(48)
        insetTop = 0
        insetBottom = 0
        cornerRadius = dp(24)
        setPadding(dp(8), 0, dp(8), 0)
        val states = arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf())
        backgroundTintList = ColorStateList(states, intArrayOf(accentContainer, Color.TRANSPARENT))
        setTextColor(ColorStateList(states, intArrayOf(accentColor, Color.WHITE)))
        rippleColor = ColorStateList.valueOf(0x33FFFFFF)
        setOnClickListener { click() }
    }

    private fun changeZoom(transform: (Float) -> Float) {
        val camera = boundCamera ?: return
        val state = camera.cameraInfo.zoomState.value ?: return
        val target = transform(state.zoomRatio).coerceIn(state.minZoomRatio, state.maxZoomRatio)
        if (target.isFinite() && target != state.zoomRatio) camera.cameraControl.setZoomRatio(target)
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

    private fun capturePhoto(
        preview: PreviewView, button: ImageButton, flash: ImageButton, status: TextView, zoomControls: LinearLayout,
    ) {
        val imageCapture = capture ?: return
        val cache = (application as PhotoApp).cache
        val file = try {
            cache.captureFile()
        } catch (_: IOException) {
            status.setText(R.string.camera_storage_full)
            status.isVisible = true
            return
        }
        fun setControlsEnabled(enabled: Boolean) {
            button.isEnabled = enabled
            flash.isEnabled = enabled
            zoomControls.children.forEach { it.isEnabled = enabled }
        }
        setControlsEnabled(false)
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
                    setControlsEnabled(true)
                }
            })
    }

    companion object {
        internal const val PHOTO_PATH = "photo_path"
        internal const val PHOTO_TAKEN_AT = "photo_taken_at"
    }
}

internal fun cameraZoomPresets(minimum: Float, maximum: Float): List<Float> = buildList {
    if (minimum < 1f) add(minimum)
    if (1f in minimum..maximum) add(1f)
    if (2f in minimum..maximum) add(2f)
}

internal fun selectedCameraZoomPreset(presets: List<Float>, currentRatio: Float): Float? =
    presets.minByOrNull { abs(it - currentRatio) }?.takeIf { abs(it - currentRatio) < 0.005f }
