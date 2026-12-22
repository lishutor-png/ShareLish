package com.example.core.security

import android.Manifest
import android.os.Build

enum class PermissionStage {
    INSTALL_TIME,
    NEXT_STAGE_RUNTIME
}

data class DeclaredPermissionSpec(
    val permissionName: String,
    val displayTitle: String,
    val stage: PermissionStage,
    val descriptionResId: Int,
    val isLocationRelated: Boolean = false
)

/**
 * Defines ShareLish's least-privilege permission policy.
 * Stage 1 does NOT prompt the user for any runtime permissions and avoids broad location access.
 */
object PermissionPolicy {

    const val NEARBY_WIFI_DEVICES_PERMISSION = "android.permission.NEARBY_WIFI_DEVICES"
    const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"
    const val FOREGROUND_SERVICE_PERMISSION = "android.permission.FOREGROUND_SERVICE"
    const val FOREGROUND_SERVICE_DATA_SYNC_PERMISSION = "android.permission.FOREGROUND_SERVICE_DATA_SYNC"

    fun requiredRuntimePermissionsForStage1(): List<String> = emptyList()

    /**
     * Returns permissions that Stage 2 discovery may request at runtime depending on API level.
     * On API 33+, NEARBY_WIFI_DEVICES is used with android:usesPermissionFlags="neverForLocation".
     */
    fun plannedDiscoveryRuntimePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> {
        return if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            // Normal install-time multicast/network permissions handle NSD on older Android versions.
            emptyList()
        }
    }

    /**
     * Optional runtime permission for visible transfer notifications on Android 13+ (API 33+).
     * Denying this permission must NOT block active encrypted transfers.
     */
    fun optionalNotificationPermission(sdkInt: Int = Build.VERSION.SDK_INT): String? {
        return if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            POST_NOTIFICATIONS_PERMISSION
        } else {
            null
        }
    }

    val stage1DeclaredPermissions: List<String> = listOf(
        Manifest.permission.INTERNET,
        Manifest.permission.ACCESS_NETWORK_STATE,
        Manifest.permission.ACCESS_WIFI_STATE,
        Manifest.permission.CHANGE_WIFI_MULTICAST_STATE,
        NEARBY_WIFI_DEVICES_PERMISSION
    )
}
