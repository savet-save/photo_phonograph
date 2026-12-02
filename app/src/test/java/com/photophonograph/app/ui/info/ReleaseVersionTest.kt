package com.photophonograph.app.ui.info

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseVersionTest {
    @Test
    fun comparesNumericPartsAndAllowsVersionPrefixes() {
        assertTrue(compareReleaseVersions("v0.10.0", "0.9.9")!! > 0)
        assertTrue(compareReleaseVersions("0.1.9", "V0.2")!! < 0)
        assertEquals(0, compareReleaseVersions("v1.2.0+build.5", "1.2"))
    }

    @Test
    fun comparesPrereleaseVersionsBeforeTheStableRelease() {
        assertTrue(compareReleaseVersions("v1.1.0", "1.1.0-rc.2")!! > 0)
        assertTrue(compareReleaseVersions("v1.1.0-rc.10", "1.1.0-rc.2")!! > 0)
        assertTrue(compareReleaseVersions("v1.1.0-1", "1.1.0-beta")!! < 0)
    }

    @Test
    fun rejectsUnrecognizedTags() {
        assertNull(compareReleaseVersions("snapshot", "0.1.0"))
        assertNull(compareReleaseVersions("v1.0.0", ""))
    }
}
