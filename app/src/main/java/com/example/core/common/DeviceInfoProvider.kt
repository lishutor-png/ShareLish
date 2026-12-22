package com.example.core.common

import android.os.Build

interface DeviceInfoProvider {
    fun getDefaultDeviceName(): String
    fun getAndroidSdkInt(): Int
}

class AndroidDeviceInfoProvider : DeviceInfoProvider {

    override fun getDefaultDeviceName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()

        val rawName = when {
            model.isBlank() && manufacturer.isBlank() -> FALLBACK_DEVICE_NAME
            model.isBlank() -> manufacturer
            manufacturer.isBlank() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }

        return rawName
            .replaceFirstChar { char -> if (char.isLowerCase()) char.titlecase() else char.toString() }
            .trim()
            .take(40)
            .ifBlank { FALLBACK_DEVICE_NAME }
    }

    override fun getAndroidSdkInt(): Int = Build.VERSION.SDK_INT

    companion object {
        const val FALLBACK_DEVICE_NAME = "Perangkat Android"
    }
}
