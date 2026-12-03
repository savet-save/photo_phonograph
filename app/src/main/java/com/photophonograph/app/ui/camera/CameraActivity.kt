package com.photophonograph.app.ui.camera

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.ui.common.dp

class CameraActivity : ComponentActivity() {
    private var capture: ImageCapture? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val content = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val preview = PreviewView(this).apply { contentDescription = getString(R.string.camera_preview) }
        content.addView(preview, FrameLayout.LayoutParams(-1, -1))
        val status = TextView(this).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            text = getString(R.string.camera_opening)
        }
        content.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(16) })
        val close = Button(this).apply {
            text = getString(R.string.back)
            setOnClickListener { finish() }
        }
        content.addView(close, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
            marginStart = dp(12)
            bottomMargin = dp(16)
        })
        val take = Button(this).apply {
            text = getString(R.string.capture)
            isEnabled = false
            setOnClickListener { capturePhoto(preview, this, status) }
        }
        content.addView(take, FrameLayout.LayoutParams(dp(96), -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(16)
        })
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(content)
        val executor = ContextCompat.getMainExecutor(this)
        val provider = ProcessCameraProvider.getInstance(this)
        provider.addListener({
            if (isDestroyed || isFinishing) return@addListener
            try {
                val camera = provider.get()
                val selector = if (camera.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA
                else CameraSelector.DEFAULT_FRONT_CAMERA
                val cameraPreview = Preview.Builder().build().apply { setSurfaceProvider(preview.surfaceProvider) }
                val photo = ImageCapture.Builder().build()
                camera.bindToLifecycle(this, selector, cameraPreview, photo)
                capture = photo
                status.text = ""
                take.isEnabled = true
            } catch (error: Exception) {
                android.util.Log.e("PhotoPhonograph", "Camera initialization failed", error)
                status.text = getString(R.string.camera_unavailable)
            }
        }, executor)
    }

    private fun capturePhoto(preview: PreviewView, button: Button, status: TextView) {
        val camera = capture ?: return
        val cache = (application as PhotoApp).cache
        val file = try {
            cache.captureFile()
        } catch (_: java.io.IOException) {
            status.text = getString(R.string.camera_storage_full)
            return
        }
        button.isEnabled = false
        status.text = getString(R.string.capturing)
        preview.display?.let { camera.targetRotation = it.rotation }
        val capturedAt = System.currentTimeMillis()
        camera.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(this),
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
                    status.text = getString(R.string.capture_failed)
                    button.isEnabled = true
                }
            })
    }

    companion object {
        internal const val PHOTO_PATH = "photo_path"
        internal const val PHOTO_TAKEN_AT = "photo_taken_at"
    }
}
