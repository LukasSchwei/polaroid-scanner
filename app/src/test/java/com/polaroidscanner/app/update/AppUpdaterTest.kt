package com.polaroidscanner.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun isNewerVersion_handlesPrefixAndSemverComparisons() {
        assertTrue(AppUpdater.isNewerVersion("v1.1", "1.0"))
        assertTrue(AppUpdater.isNewerVersion("1.1.0", "1.0"))
        assertTrue(AppUpdater.isNewerVersion("v1.10", "v1.2"))
        assertTrue(AppUpdater.isNewerVersion("v2.0", "1.9.9"))
        assertTrue(AppUpdater.isNewerVersion("v1.2-beta1", "1.1"))

        assertFalse(AppUpdater.isNewerVersion("v1.0", "1.0"))
        assertFalse(AppUpdater.isNewerVersion("v1.1.0", "1.1"))
        assertFalse(AppUpdater.isNewerVersion("v1.0", "1.1"))
        assertFalse(AppUpdater.isNewerVersion("v0.9.9", "1.0"))
    }

    @Test
    fun isNewerVersion_rejectsMalformedStrings() {
        assertFalse(AppUpdater.isNewerVersion("", "1.0"))
        assertFalse(AppUpdater.isNewerVersion("latest", "1.0"))
        assertFalse(AppUpdater.isNewerVersion("v1.2", "invalid"))
    }
}
