package com.photophonograph.app.data.library

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhotoCacheTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun systemCaptureSurvivesCacheCleanupAndCanBeRestored() = runBlocking {
        val root = temp.newFolder()
        val cache = PhotoCache(root)
        val pending = cache.systemCaptureFile().apply { writeText("pending") }
        val abandoned = cache.systemCaptureFile().apply { writeText("abandoned") }
        cache.release(abandoned)

        cache.clear()
        assertTrue(pending.isFile)
        assertFalse(abandoned.exists())

        val restoredCache = PhotoCache(root)
        assertEquals(pending, restoredCache.restoreSystemCapture(pending.name))
        restoredCache.clear()
        assertTrue(pending.isFile)
        restoredCache.discard(pending)
        assertFalse(pending.exists())
    }

    @Test
    fun systemCaptureRestoreRejectsPathsOutsideItsDirectory() {
        val cache = PhotoCache(temp.newFolder())
        assertNull(cache.restoreSystemCapture("../capture-123.jpg"))
        assertNull(cache.restoreSystemCapture("capture-123.png"))
    }
}
