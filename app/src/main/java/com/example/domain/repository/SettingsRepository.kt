package com.example.domain.repository

import com.example.core.common.AppResult
import com.example.domain.model.AppSettings
import com.example.domain.model.FilePickerMode
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.ThemeMode
import kotlinx.coroutines.flow.Flow

interface SettingsRepository {
    val settings: Flow<AppSettings>
    suspend fun updateDeviceName(name: String): AppResult<Unit>
    suspend fun resetDeviceName(): AppResult<Unit>
    suspend fun updateThemeMode(themeMode: ThemeMode): AppResult<Unit>
    suspend fun updateStorageFolder(folderOption: StorageFolderOption): AppResult<Unit>
    suspend fun updateFilePickerMode(mode: FilePickerMode): AppResult<Unit> = AppResult.Success(Unit)
    suspend fun getOrCreateAnonymousDeviceId(): String
}
