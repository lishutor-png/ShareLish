package com.example.domain.model

data class DeviceIdentity(
    val displayName: String,
    val defaultModelName: String,
    val isCustomName: Boolean
)

data class AppSettings(
    val deviceIdentity: DeviceIdentity,
    val themeMode: ThemeMode,
    val storageFolder: StorageFolderOption,
    val filePickerMode: FilePickerMode = FilePickerMode.SYSTEM_DOCUMENT_PICKER
)
