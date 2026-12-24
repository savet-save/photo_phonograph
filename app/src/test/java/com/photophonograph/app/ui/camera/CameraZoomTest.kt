package com.photophonograph.app.ui.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraZoomTest {
    @Test
    fun showsOnlyPresetsWithinTheCameraRange() {
        assertEquals(listOf(1f), cameraZoomPresets(1f, 1f))
        assertEquals(listOf(1f), cameraZoomPresets(1f, 1.99f))
        assertEquals(listOf(1f, 2f), cameraZoomPresets(1f, 2f))
        assertEquals(listOf(0.6f, 1f), cameraZoomPresets(0.6f, 1.5f))
        assertEquals(listOf(0.5f, 1f, 2f), cameraZoomPresets(0.5f, 8f))
        assertEquals(listOf(0.7f, 1f, 2f), cameraZoomPresets(0.7f, 8f))
    }

    @Test
    fun offersTheSeparateUltraWideLensOnlyWhenNativeZoomCannotZoomOut() {
        assertEquals(listOf(0.55f, 1f, 2f), cameraZoomPresets(1f, 8f, ultraWide = 0.55f))
        assertEquals(listOf(0.6f, 1f, 2f), cameraZoomPresets(0.6f, 8f, ultraWide = 0.55f))
    }

    @Test
    fun reservesPresetHighlightForMatchingRatios() {
        val presets = cameraZoomPresets(0.6f, 8f)
        assertEquals(0.6f, selectedCameraZoomPreset(presets, 0.6f))
        assertEquals(2f, selectedCameraZoomPreset(presets, 1.998f))
        assertNull(selectedCameraZoomPreset(presets, 1.4f))
        assertNull(selectedCameraZoomPreset(presets, 5f))
    }
}
