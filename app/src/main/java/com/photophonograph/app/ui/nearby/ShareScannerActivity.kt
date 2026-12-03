package com.photophonograph.app.ui.nearby

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.photophonograph.app.R
import com.photophonograph.app.ui.common.accentColor
import com.photophonograph.app.ui.common.applySystemInsets
import com.photophonograph.app.ui.common.dp
import com.photophonograph.app.ui.common.iconButton
import com.photophonograph.app.ui.common.inkColor
import com.photophonograph.app.ui.common.label
import com.photophonograph.app.ui.common.mutedColor
import com.photophonograph.app.ui.common.paperColor
import com.photophonograph.app.ui.common.rounded
import java.util.concurrent.Executors

class ShareScannerActivity : ComponentActivity() {
    private val analyzer = Executors.newSingleThreadExecutor()
    private val reader = QRCodeReader()
    private var lastFrame = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(paperColor)
            applySystemInsets(includeSystemBars = true)
        }
        val toolbar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), dp(8))
            addView(iconButton(R.drawable.ic_back, getString(R.string.back), inkColor, Color.TRANSPARENT, ::finish),
                LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(label(getString(R.string.scan_to_receive), 22f, bold = true).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            }, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dp(8) })
        }
        page.addView(toolbar)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        page.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val side = dp((resources.configuration.screenWidthDp - 40).coerceIn(120, 380))
        val cameraFrame = FrameLayout(this).apply {
            background = rounded(inkColor, 22)
            clipToOutline = true
        }
        body.addView(cameraFrame, LinearLayout.LayoutParams(side, side))
        val preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            contentDescription = getString(R.string.scanner_preview)
        }
        cameraFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        cameraFrame.addView(FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(2), Color.WHITE)
            }
        }, FrameLayout.LayoutParams(side * 3 / 4, side * 3 / 4, Gravity.CENTER))
        val status = label(getString(R.string.camera_opening), 15f, mutedColor).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        setContentView(page)

        val camera = ProcessCameraProvider.getInstance(this)
        fun report(message: String) {
            if (status.text != message) status.text = message
        }
        camera.addListener({
            if (isFinishing || isDestroyed) return@addListener
            try {
                val provider = camera.get()
                val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                val stream = Preview.Builder().build().apply { setSurfaceProvider(preview.surfaceProvider) }
                val images = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                images.setAnalyzer(analyzer) { frame ->
                    val code = frame.use(::decodeFrame) ?: return@setAnalyzer
                    val qr = ShareQr.decode(code)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            when {
                                qr == null -> report(getString(R.string.unexpected_qr))
                                !qr.isCurrent() -> report(getString(R.string.qr_expired_scan_again))
                                else -> {
                                    setResult(RESULT_OK, Intent().putExtra(QR_TEXT, code))
                                    finish()
                                }
                            }
                        }
                    }
                }
                provider.bindToLifecycle(this, selector, stream, images)
                status.setTextColor(accentColor)
                report(getString(R.string.qr_scan_aim))
            } catch (error: Exception) {
                android.util.Log.w("PhotoPhonograph", "Unable to open share scanner", error)
                report(getString(R.string.scanner_unavailable))
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun decodeFrame(frame: ImageProxy): String? {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrame < 120) return null
        lastFrame = now
        val plane = frame.planes.firstOrNull() ?: return null
        val width = frame.width
        val height = frame.height
        val luminance = ByteArray(width * height)
        val buffer = plane.buffer.duplicate()
        val start = buffer.position()
        if (plane.pixelStride != 1 || width > plane.rowStride ||
            start + (height - 1) * plane.rowStride + width > buffer.limit()
        ) return null
        repeat(height) { row ->
            buffer.position(start + row * plane.rowStride)
            buffer.get(luminance, row * width, width)
        }
        val edge = minOf(width, height)
        val source = PlanarYUVLuminanceSource(
            luminance, width, height, (width - edge) / 2, (height - edge) / 2, edge, edge, false
        )
        return try {
            reader.decode(BinaryBitmap(HybridBinarizer(source))).text
        } catch (_: ReaderException) {
            null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        analyzer.shutdown()
    }

    companion object {
        internal const val QR_TEXT = "share_qr_text"
    }
}
