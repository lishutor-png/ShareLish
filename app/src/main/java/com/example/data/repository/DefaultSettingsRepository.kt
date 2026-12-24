package com.example.data.repository

import com.example.core.common.AppError
import com.example.core.common.AppResult
import com.example.core.common.DeviceInfoProvider
import com.example.data.local.PreferencesDataSource
import com.example.domain.model.AppSettings
import com.example.domain.model.DeviceIdentity
import com.example.domain.model.FilePickerMode
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.ThemeMode
import com.example.domain.repository.SettingsRepository
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class DefaultSettingsRepository(
    private val preferencesDataSource: PreferencesDataSource,
    private val deviceInfoProvider: DeviceInfoProvider
) : SettingsRepository {

    private val deviceIdMutex = Mutex()

    override val settings: Flow<AppSettings> = preferencesDataSource.preferencesFlow.map { prefs ->
        val defaultModelName = deviceInfoProvider.getDefaultDeviceName()
        val storedCustom = prefs.customDeviceName?.trim()?.takeIf { it.isNotEmpty() }
        val isCustom = storedCustom != null
        AppSettings(
            deviceIdentity = DeviceIdentity(
                displayName = storedCustom ?: defaultModelName,
                defaultModelName = defaultModelName,
                isCustomName = isCustom
            ),
            themeMode = ThemeMode.fromStorageKey(prefs.themeModeKey),
            storageFolder = StorageFolderOption.fromStorageKey(prefs.storageFolderKey),
            filePickerMode = FilePickerMode.fromStorageKey(prefs.filePickerModeKey)
        )
    }

    override suspend fun updateDeviceName(name: String): AppResult<Unit> {
        return try {
            preferencesDataSource.setCustomDeviceName(name.trim())
            AppResult.Success(Unit)
        } catch (throwable: Throwable) {
            AppResult.Error(AppError.StorageWriteFailed(throwable))
        }
    }

    override suspend fun resetDeviceName(): AppResult<Unit> {
        return try {
            preferencesDataSource.clearCustomDeviceName()
            AppResult.Success(Unit)
        } catch (throwable: Throwable) {
            AppResult.Error(AppError.StorageWriteFailed(throwable))
        }
    }

    override suspend fun updateThemeMode(themeMode: ThemeMode): AppResult<Unit> {
        return try {
            preferencesDataSource.setThemeModeKey(themeMode.storageKey)
            AppResult.Success(Unit)
        } catch (throwable: Throwable) {
            AppResult.Error(AppError.StorageWriteFailed(throwable))
        }
    }

    override suspend fun updateStorageFolder(folderOption: StorageFolderOption): AppResult<Unit> {
        return try {
            preferencesDataSource.setStorageFolderKey(folderOption.storageKey)
            AppResult.Success(Unit)
        } catch (throwable: Throwable) {
            AppResult.Error(AppError.StorageWriteFailed(throwable))
        }
    }

    override suspend fun updateFilePickerMode(mode: FilePickerMode): AppResult<Unit> {
        return try {
            preferencesDataSource.setFilePickerModeKey(mode.storageKey)
            AppResult.Success(Unit)
        } catch (throwable: Throwable) {
            AppResult.Error(AppError.StorageWriteFailed(throwable))
        }
    }

    override suspend fun getOrCreateAnonymousDeviceId(): String = deviceIdMutex.withLock {
        val existing = preferencesDataSource.preferencesFlow.first().anonymousDeviceId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (existing != null) return existing

        val generated = UUID.randomUUID().toString().replace("-", "").take(16)
        runCatching {
            preferencesDataSource.setAnonymousDeviceId(generated)
        }
        return generated
    }
}
