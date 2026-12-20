package com.codeplant.portal.engine

/**
 * Pure-Kotlin update-type & post-restart release-notes policy (zero Android / org.json dependencies).
 */
object UpdateFlowPolicy {

    fun decideUpdateType(
        currentCode: Int,
        currentWebVersion: String,
        remoteCode: Int,
        remoteWebVersion: String,
        hasWebBundleUrl: Boolean,
    ): String {
        return when {
            remoteCode > currentCode -> "apk"
            remoteWebVersion.isNotBlank() && remoteWebVersion != currentWebVersion && hasWebBundleUrl -> "web"
            else -> "none"
        }
    }

    fun shouldShowJustUpdated(
        currentCode: Int,
        currentWebVersion: String,
        recordedVersion: String,
        recordedMode: String,
        recordedTargetCode: Int,
    ): Boolean {
        if (recordedVersion.isBlank()) return false
        return when (recordedMode) {
            "apk" -> recordedTargetCode > 0 && currentCode >= recordedTargetCode
            "web" -> currentWebVersion == recordedVersion
            else -> false
        }
    }
}
