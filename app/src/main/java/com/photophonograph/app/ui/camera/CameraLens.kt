package com.photophonograph.app.ui.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.util.Log
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import kotlin.math.hypot

internal data class CameraLens(
    val selector: CameraSelector,
    val baseRatio: Float = 1f,
    val minimumZoom: Float = 1f,
    val physicalId: String? = null,
    val hasFlash: Boolean = true,
) {
    val minimumRatio get() = baseRatio * minimumZoom
}

// A logical camera may list the shortest focal length first even though 1× uses a different sensor.
internal class PrimaryLensProbe : CameraCaptureSession.CaptureCallback() {
    @Volatile var firstFrame: TotalCaptureResult? = null
        private set

    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
        if (firstFrame == null) firstFrame = result
    }
}

internal data class LensOptics(val focalLength: Float?, val diagonal: Float?, val calibratedFocal: Float?) {
    fun ratioTo(primary: LensOptics): Float? {
        val ratio = when {
            focalLength != null && diagonal != null && primary.focalLength != null && primary.diagonal != null ->
                (focalLength / diagonal) / (primary.focalLength / primary.diagonal)
            calibratedFocal != null && primary.calibratedFocal != null -> calibratedFocal / primary.calibratedFocal
            else -> return null
        }
        return ratio.takeIf { it.isFinite() && it > 0f }
    }
}

private fun CameraCharacteristics.optics(activeFocal: Float? = null): LensOptics {
    val focal = activeFocal?.takeIf { it.isFinite() && it > 0f }
        ?: get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull { it.isFinite() && it > 0f }
    val sensor = get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val diagonal = sensor?.let { hypot(it.width, it.height) }?.takeIf { it > 0f }
    val calibration = get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
    val active = get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
    val calibrated = if (calibration != null && calibration.size >= 2 && active != null && !active.isEmpty) {
        hypot(calibration[0], calibration[1]) / hypot(active.width().toFloat(), active.height().toFloat())
    } else null
    return LensOptics(focal, diagonal, calibrated)
}

private fun CameraManager.characteristicsOrNull(id: String) = try {
    getCameraCharacteristics(id)
} catch (error: Exception) {
    // One inaccessible physical ID must not discard the other usable lenses.
    Log.w("PhotoPhonograph", "Cannot read camera metadata for $id", error)
    null
}

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal fun CameraManager.findUltraWideLenses(
    primary: CameraInfo, available: List<CameraInfo>, frame: TotalCaptureResult?,
): List<CameraLens> {
    val primaryId = Camera2CameraInfo.from(primary).cameraId
    val activeId = if (Build.VERSION.SDK_INT >= 29) {
        frame?.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
    } else null
    val main = activeId?.let { characteristicsOrNull(it) } ?: characteristicsOrNull(primaryId)
    val reference = main?.optics(frame?.get(CaptureResult.LENS_FOCAL_LENGTH))
    val lenses = mutableListOf<CameraLens>()
    for (info in available) {
        if (info.lensFacing != CameraSelector.LENS_FACING_BACK) continue
        try {
            val id = Camera2CameraInfo.from(info).cameraId
            val logical = characteristicsOrNull(id)
            val minimum = info.zoomState.value?.minZoomRatio ?: if (Build.VERSION.SDK_INT >= 30) {
                logical?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1f
            } else 1f
            if (id != primaryId && minimum < 1f) {
                // Another logical rear camera can expose its own native zoom-out range.
                lenses += CameraLens(info.cameraSelector, minimumZoom = minimum)
            }
            if (logical == null || reference == null) continue
            if (id != primaryId && id != activeId && minimum >= 1f) {
                val ratio = logical.optics().ratioTo(reference)
                if (ratio != null) lenses += CameraLens(info.cameraSelector, ratio)
            }
            for (physicalId in logical.physicalCameraIds) {
                if (physicalId == activeId || physicalId == primaryId) continue
                val physical = characteristicsOrNull(physicalId) ?: continue
                val ratio = physical.optics().ratioTo(reference) ?: continue
                val hasFlash = physical.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                lenses += CameraLens(info.cameraSelector, ratio, physicalId = physicalId, hasFlash = hasFlash)
            }
        } catch (error: Exception) {
            Log.w("PhotoPhonograph", "Unable to inspect rear camera", error)
        }
    }
    return lenses.filter { it.minimumRatio in 0.01f..0.9f }
        .sortedBy { it.minimumRatio }
}

// CameraX negotiates sizes against the logical camera. A smaller physical sensor may
// reject the main camera's default JPEG or preview resolution.
internal fun CameraManager.limitPhysicalResolutions(id: String, preview: Preview.Builder, capture: ImageCapture.Builder) {
    val streams = getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
    streams.getOutputSizes(SurfaceTexture::class.java)?.let { preview.setResolutionSelector(it.physicalResolutions()) }
    streams.getOutputSizes(ImageFormat.JPEG)?.let { capture.setResolutionSelector(it.physicalResolutions()) }
}

private fun Array<Size>.physicalResolutions(): ResolutionSelector {
    val supported = toSet()
    return ResolutionSelector.Builder().setResolutionFilter { sizes, _ ->
        sizes.filter { it in supported }
    }.build()
}
