package com.photophonograph.app.ui.camera

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.widget.TooltipCompat
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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

    private data class CameraSession(val lens: CameraLens, val camera: Camera, val preview: Preview, val photo: ImageCapture)

    private lateinit var preview: PreviewView
    private lateinit var focusRing: View
    private lateinit var take: ImageButton
    private lateinit var flash: ImageButton
    private lateinit var status: TextView
    private lateinit var zoomControls: CameraZoomBar
    private lateinit var zoomReadout: TextView
    private val numberFormat by lazy {
        NumberFormat.getNumberInstance(resources.configuration.locales[0]).apply { maximumFractionDigits = 2 }
    }
    private lateinit var cameraProvider: ProcessCameraProvider
    private lateinit var primaryLens: CameraLens
    private lateinit var primaryInfo: CameraInfo
    private var lensProbe: PrimaryLensProbe? = null
    private var primaryZoom: ZoomState? = null
    private var wideLenses = emptyList<CameraLens>()
    private val ultraWideLens get() = wideLenses.firstOrNull()
    private var session: CameraSession? = null
    private var pendingZoom: Float? = null
    private var previewTimeout: Job? = null
    private var displayedZoom: Float? = null
    private var hideReadout: Job? = null
    private var flashMode = FlashMode.OFF
    private var focusRequest = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        flashMode = FlashMode.entries.find { it.name == savedInstanceState?.getString("flashMode") } ?: FlashMode.OFF
        val content = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply { contentDescription = getString(R.string.camera_preview) }
        content.addView(preview, FrameLayout.LayoutParams(-1, -1))

        focusRing = View(this).apply {
            isVisible = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        content.addView(focusRing, FrameLayout.LayoutParams(dp(54), dp(54)))
        val controls = FrameLayout(this)
        content.addView(controls, FrameLayout.LayoutParams(-1, -1))

        status = label(getString(R.string.camera_opening), 14f, Color.WHITE).apply {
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
        flash = cameraButton(flashMode.icon, flashMode.description, 0xB3000000.toInt()) {
            flashMode = FlashMode.entries[(flashMode.ordinal + 1) % FlashMode.entries.size]
            session?.photo?.flashMode = flashMode.mode
            updateFlashButton(it)
        }.apply {
            updateFlashButton(this)
            isVisible = false
        }
        controls.addView(flash, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.RIGHT).apply {
            rightMargin = dp(16)
            topMargin = dp(16)
        })
        zoomControls = CameraZoomBar(this).apply {
            onZoom = { ratio -> if (take.isEnabled) changeZoom { ratio } }
            onSystemWide = {
                setResult(SYSTEM_WIDE)
                finish()
            }
        }
        zoomReadout = label("", 14f, Color.WHITE, bold = true).apply {
            isVisible = false
            gravity = Gravity.CENTER
            background = rounded(0x70000000, 16)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        val zoomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(zoomReadout, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
            addView(zoomControls, LinearLayout.LayoutParams(-2, -2))
        }
        take = cameraButton(R.drawable.ic_camera_shutter, R.string.capture, accentColor) {
            capturePhoto()
        }.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isEnabled = false
        }
        controls.addView(take, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(20)
        })
        controls.addView(zoomPanel, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(120)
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
        preview.previewStreamState.observe(this) { state ->
            if (state == PreviewView.StreamState.STREAMING) finishLensSwitch()
        }

        val executor = ContextCompat.getMainExecutor(this)
        val provider = ProcessCameraProvider.getInstance(this)
        provider.addListener({
            if (isDestroyed || isFinishing) return@addListener
            try {
                cameraProvider = provider.get()
                val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                primaryLens = CameraLens(selector)
                primaryInfo = selector.filter(cameraProvider.availableCameraInfos).first()
                primaryZoom = primaryInfo.zoomState.value
                if (primaryInfo.lensFacing == CameraSelector.LENS_FACING_BACK &&
                    (primaryZoom?.minZoomRatio ?: 1f) >= 1f
                ) {
                    lensProbe = PrimaryLensProbe()
                    preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                }
                val ratio = savedInstanceState?.getFloat("zoomRatio", 1f)?.takeIf { it.isFinite() } ?: 1f
                bindLens(primaryLens, ratio)
            } catch (error: Exception) {
                Log.e("PhotoPhonograph", "Camera initialization failed", error)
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
        val ratio = pendingZoom ?: session?.let { active ->
            active.camera.cameraInfo.zoomState.value?.let { it.zoomRatio * active.lens.baseRatio }
        }
        ratio?.let { outState.putFloat("zoomRatio", it) }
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

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun bindLens(lens: CameraLens, target: Float, fallbackZoom: Float = 1f) {
        previewTimeout?.cancel()
        setCaptureControlsEnabled(false)
        flash.isVisible = false
        focusRequest++
        focusRing.isVisible = false
        status.setText(R.string.camera_opening)
        status.isVisible = true
        session?.let { previous ->
            previous.camera.cameraInfo.zoomState.removeObservers(this)
            cameraProvider.unbind(previous.preview, previous.photo)
        }
        session = null
        pendingZoom = target

        try {
            val previewBuilder = Preview.Builder()
            val captureBuilder = ImageCapture.Builder()
            lensProbe?.let { Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(it) }
            lens.physicalId?.let { id ->
                // Pin both outputs so that the saved photo uses the previewed lens.
                Camera2Interop.Extender(previewBuilder).setPhysicalCameraId(id)
                Camera2Interop.Extender(captureBuilder).setPhysicalCameraId(id)
                getSystemService(CameraManager::class.java).limitPhysicalResolutions(id, previewBuilder, captureBuilder)
            }
            val cameraPreview = previewBuilder.build()
            val photo = captureBuilder.build()
            val camera = cameraProvider.bindToLifecycle(this, lens.selector, cameraPreview, photo)
            val current = CameraSession(lens, camera, cameraPreview, photo)
            session = current
            camera.cameraInfo.zoomState.observe(this) { state ->
                if (lens == primaryLens) primaryZoom = state
                if (pendingZoom == null) renderZoom(current, state)
            }
            previewTimeout = lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    delay(8_000)
                    lensFailed(lens, fallbackZoom)
                }
            }
            cameraPreview.setSurfaceProvider(preview.surfaceProvider)
        } catch (error: Exception) {
            Log.w("PhotoPhonograph", "Unable to bind camera lens", error)
            lensFailed(lens, fallbackZoom)
        }
    }

    private fun lensFailed(lens: CameraLens, fallbackZoom: Float) {
        if (lens == ultraWideLens) {
            wideLenses = wideLenses.drop(1)
            val next = ultraWideLens
            if (next != null) {
                bindLens(next, pendingZoom ?: next.minimumRatio, fallbackZoom)
            } else {
                Toast.makeText(this, R.string.camera_wide_failed, Toast.LENGTH_SHORT).show()
                bindLens(primaryLens, fallbackZoom)
            }
        } else {
            previewTimeout?.cancel()
            status.setText(R.string.camera_unavailable)
        }
    }

    private fun finishLensSwitch() {
        val target = pendingZoom ?: return
        val current = session ?: return
        val state = current.camera.cameraInfo.zoomState.value ?: return
        previewTimeout?.cancel()
        lensProbe?.let { probe ->
            lensProbe = null
            if (state.minZoomRatio >= 1f) {
                wideLenses = runCatching {
                    getSystemService(CameraManager::class.java).findUltraWideLenses(
                        primaryInfo, cameraProvider.availableCameraInfos, probe.firstFrame,
                    )
                }.onFailure { Log.w("PhotoPhonograph", "Unable to inspect ultra-wide cameras", it) }
                    .getOrDefault(emptyList())
                val restored = ultraWideLens
                if (target < 1f && restored != null) {
                    bindLens(restored, target)
                    return
                }
            }
        }
        pendingZoom = null
        applyZoom(current, state, target)
        flash.isVisible = current.lens.hasFlash && current.camera.cameraInfo.hasFlashUnit()
        if (flash.isVisible) current.photo.flashMode = flashMode.mode
        status.isVisible = false
        setCaptureControlsEnabled(true)
        renderZoom(current, current.camera.cameraInfo.zoomState.value ?: state)
    }

    private fun renderZoom(current: CameraSession, state: ZoomState) {
        val range = primaryZoom ?: return
        val ratios = cameraZoomPresets(range.minZoomRatio, range.maxZoomRatio, ultraWideLens?.minimumRatio)
        val ratio = state.zoomRatio * current.lens.baseRatio
        val offerSystemWide = primaryInfo.lensFacing == CameraSelector.LENS_FACING_BACK &&
            range.minZoomRatio >= 1f && ultraWideLens == null
        zoomControls.render(ratios, ratio, offerSystemWide)
        if (displayedZoom != null && displayedZoom != ratio) showZoomReadout(ratio)
        displayedZoom = ratio
    }

    private fun showZoomReadout(ratio: Float) {
        val formatted = numberFormat.format(ratio.toDouble())
        val text = getString(R.string.camera_zoom_ratio, formatted)
        if (zoomReadout.text != text) {
            zoomReadout.text = text
            zoomReadout.contentDescription = getString(R.string.camera_zoom_current, formatted)
        }
        if (hideReadout?.isActive != true) {
            zoomReadout.animate().cancel()
            if (!zoomReadout.isVisible) zoomReadout.alpha = 0f
            zoomReadout.isVisible = true
            zoomReadout.animate().alpha(1f).setDuration(120).start()
        }
        hideReadout?.cancel()
        hideReadout = lifecycleScope.launch {
            delay(3_000)
            zoomReadout.animate().alpha(0f).setDuration(220).withEndAction {
                zoomReadout.isVisible = false
            }.start()
        }
    }

    private fun changeZoom(transform: (Float) -> Float) {
        val current = session ?: return
        val state = current.camera.cameraInfo.zoomState.value ?: return
        val ratio = state.zoomRatio * current.lens.baseRatio
        val target = transform(ratio)
        if (!target.isFinite()) return

        val wide = ultraWideLens
        val exceedsWideRange = current.lens == wide && target > state.maxZoomRatio * current.lens.baseRatio
        val lens = if (wide != null && target < 1f && !exceedsWideRange) wide else primaryLens
        if (lens == current.lens) applyZoom(current, state, target)
        else bindLens(lens, target, fallbackZoom = ratio)
    }

    private fun applyZoom(current: CameraSession, state: ZoomState, target: Float) {
        val scale = current.lens.baseRatio
        val minimum = if (current.lens == primaryLens) state.minZoomRatio
            else maxOf(current.lens.minimumZoom, state.minZoomRatio)
        val local = (target / scale).coerceIn(minimum, state.maxZoomRatio)
        if (local != state.zoomRatio) current.camera.cameraControl.setZoomRatio(local)
    }

    private fun focusAt(preview: PreviewView, ring: View, x: Float, y: Float) {
        val camera = session?.camera ?: return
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

    private fun setCaptureControlsEnabled(enabled: Boolean) {
        take.isEnabled = enabled
        flash.isEnabled = enabled
        zoomControls.children.forEach { it.isEnabled = enabled }
    }

    private fun capturePhoto() {
        val imageCapture = session?.photo ?: return
        val cache = (application as PhotoApp).cache
        val file = try {
            cache.captureFile()
        } catch (_: IOException) {
            status.setText(R.string.camera_storage_full)
            status.isVisible = true
            return
        }
        setCaptureControlsEnabled(false)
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
                    setCaptureControlsEnabled(true)
                }
            })
    }

    companion object {
        internal const val SYSTEM_WIDE = RESULT_FIRST_USER
        internal const val PHOTO_PATH = "photo_path"
        internal const val PHOTO_TAKEN_AT = "photo_taken_at"
    }
}

internal fun cameraZoomPresets(minimum: Float, maximum: Float, ultraWide: Float? = null): List<Float> = buildList {
    if (minimum < 1f) add(minimum) else if (ultraWide != null) add(ultraWide)
    if (1f in minimum..maximum) add(1f)
    if (2f in minimum..maximum) add(2f)
}

internal fun selectedCameraZoomPreset(presets: List<Float>, currentRatio: Float): Float? =
    presets.minByOrNull { abs(it - currentRatio) }?.takeIf { abs(it - currentRatio) < 0.005f }
