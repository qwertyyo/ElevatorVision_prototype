package com.example.elevatorvision.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatePromptTest {
    private fun release(versionCode: Long) = AppRelease(
        versionCode = versionCode,
        size = 50_000_000L,
        sha256 = "0".repeat(64),
        notes = "테스트"
    )

    @Test
    fun promptsOncePerNewerVersionWhenIdle() {
        assertFalse(shouldShowStartupUpdateDialog(null, null, isBusy = false))
        assertTrue(shouldShowStartupUpdateDialog(release(17), null, isBusy = false))
        assertFalse(shouldShowStartupUpdateDialog(release(17), 17, isBusy = false))
        assertTrue(shouldShowStartupUpdateDialog(release(18), 17, isBusy = false))
        assertFalse(shouldShowStartupUpdateDialog(release(18), 17, isBusy = true))
    }

    @Test
    fun startingUpdateRecordsPromptedVersionSoDialogDoesNotReopen() {
        assertEquals(19L, nextPromptedVersionCodeOnStart(release(19), null, null))
        assertEquals(19L, nextPromptedVersionCodeOnStart(null, release(19), null))
        assertEquals(18L, nextPromptedVersionCodeOnStart(null, null, 18L))
        assertNull(nextPromptedVersionCodeOnStart(null, null, null))
    }
}
