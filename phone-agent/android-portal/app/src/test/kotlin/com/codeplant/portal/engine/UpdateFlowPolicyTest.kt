package com.codeplant.portal.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateFlowPolicyTest {

    @Test
    fun apkUpgradeTakesPriorityWhenRemoteCodeIsHigher() {
        val type = UpdateFlowPolicy.decideUpdateType(
            currentCode = 26,
            currentWebVersion = "1.8.0",
            remoteCode = 27,
            remoteWebVersion = "1.8.0",
            hasWebBundleUrl = true,
        )
        assertEquals("apk", type)
    }

    @Test
    fun webHotUpdateChosenWhenVersionCodeMatchesAndBundleExists() {
        val type = UpdateFlowPolicy.decideUpdateType(
            currentCode = 27,
            currentWebVersion = "1.9.0",
            remoteCode = 27,
            remoteWebVersion = "1.9.1",
            hasWebBundleUrl = true,
        )
        assertEquals("web", type)
    }

    @Test
    fun returnsNoneWhenWebBundleMissingOrAlreadyCurrent() {
        assertEquals(
            "none",
            UpdateFlowPolicy.decideUpdateType(
                currentCode = 27,
                currentWebVersion = "1.9.0",
                remoteCode = 27,
                remoteWebVersion = "1.9.1",
                hasWebBundleUrl = false,
            ),
        )
        assertEquals(
            "none",
            UpdateFlowPolicy.decideUpdateType(
                currentCode = 27,
                currentWebVersion = "1.9.0",
                remoteCode = 27,
                remoteWebVersion = "1.9.0",
                hasWebBundleUrl = true,
            ),
        )
    }

    @Test
    fun justUpdatedBannerValidatesActualInstalledVersion() {
        // User cancelled APK installer -> still on code 26, target was 27
        assertFalse(
            UpdateFlowPolicy.shouldShowJustUpdated(
                currentCode = 26,
                currentWebVersion = "1.8.0",
                recordedVersion = "1.9.0",
                recordedMode = "apk",
                recordedTargetCode = 27,
            ),
        )
        // APK actually upgraded to 27
        assertTrue(
            UpdateFlowPolicy.shouldShowJustUpdated(
                currentCode = 27,
                currentWebVersion = "1.9.0",
                recordedVersion = "1.9.0",
                recordedMode = "apk",
                recordedTargetCode = 27,
            ),
        )
        // Web bundle hot-reloaded to 1.9.1
        assertTrue(
            UpdateFlowPolicy.shouldShowJustUpdated(
                currentCode = 27,
                currentWebVersion = "1.9.1",
                recordedVersion = "1.9.1",
                recordedMode = "web",
                recordedTargetCode = 27,
            ),
        )
        // Blank version never shows banner
        assertFalse(
            UpdateFlowPolicy.shouldShowJustUpdated(
                currentCode = 27,
                currentWebVersion = "1.9.0",
                recordedVersion = "",
                recordedMode = "apk",
                recordedTargetCode = 27,
            ),
        )
    }
}
