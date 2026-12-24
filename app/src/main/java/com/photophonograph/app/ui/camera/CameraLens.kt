package com.photophonograph.app.ui.camera

import android.hardware.camera2.CameraCharacteristics
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import kotlin.math.hypot

internal data class CameraLens(
    val selector: CameraSelector,
    val baseRatio: Float = 1f,
    val physicalId: String? = null,
    val hasFlash: Boolean = true,
)

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal fun findUltraWideLens(primary: CameraInfo, available: List<CameraInfo>): CameraLens? {
    if (primary.lensFacing != CameraSelector.LENS_FACING_BACK ||
        (primary.zoomState.value?.minZoomRatio ?: 1f) < 1f
    ) return null

    val primaryCamera = Camera2CameraInfo.from(primary)
    val primaryFocalLength = primaryCamera.normalizedFocalLength() ?: return null
    val separateCameras = available.asSequence()
        .filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
        .mapNotNull { info ->
            val focalLength = Camera2CameraInfo.from(info).normalizedFocalLength() ?: return@mapNotNull null
            CameraLens(info.cameraSelector, focalLength / primaryFocalLength)
        }
    val physicalCameras = primary.physicalCameraInfos.asSequence().mapNotNull { info ->
        val physical = Camera2CameraInfo.from(info)
        val focalLength = physical.normalizedFocalLength() ?: return@mapNotNull null
        val hasFlash = physical.getCameraCharacteristic(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        CameraLens(primary.cameraSelector, focalLength / primaryFocalLength, physical.cameraId, hasFlash)
    }
    return (separateCameras + physicalCameras)
        .filter { it.baseRatio in 0.01f..0.9f }
        .minByOrNull { it.baseRatio }
}

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
private fun Camera2CameraInfo.normalizedFocalLength(): Float? {
    val focalLength = getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        ?.firstOrNull() ?: return null
    val size = getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
    val diagonal = hypot(size.width, size.height)
    return (focalLength / diagonal).takeIf { it.isFinite() && it > 0f }
}
