package com.example.data.local

import kotlinx.coroutines.flow.Flow

data class StoredPreferences(
    val customDeviceName: String? = null,
    val themeModeKey: String? = null,
    val storageFolderKey: String? = null,
    val anonymousDeviceId: String? = null,
    val filePickerModeKey: String? = null
)

interface PreferencesDataSource {
    val preferencesFlow: Flow<StoredPreferences>
    suspend fun setCustomDeviceName(name: String)
    suspend fun clearCustomDeviceName()
    suspend fun setThemeModeKey(key: String)
    suspend fun setStorageFolderKey(key: String)
    suspend fun setAnonymousDeviceId(id: String)
    suspend fun setFilePickerModeKey(key: String) {}
}
