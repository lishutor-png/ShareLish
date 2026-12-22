package com.example

import com.example.core.common.AppError
import com.example.core.common.AppResult
import com.example.core.common.DeviceInfoProvider
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultSettingsRepository
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.ThemeMode
import com.example.domain.usecase.ResetDeviceNameUseCase
import com.example.domain.usecase.UpdateDeviceNameUseCase
import com.example.domain.usecase.UpdateStorageFolderUseCase
import com.example.domain.usecase.UpdateThemeModeUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRepositoryTest {

    private class FakePreferencesDataSource : PreferencesDataSource {
        private val state = MutableStateFlow(StoredPreferences())
        override val preferencesFlow: Flow<StoredPreferences> = state

        override suspend fun setCustomDeviceName(name: String) {
            state.update { it.copy(customDeviceName = name) }
        }

        override suspend fun clearCustomDeviceName() {
            state.update { it.copy(customDeviceName = null) }
        }

        override suspend fun setThemeModeKey(key: String) {
            state.update { it.copy(themeModeKey = key) }
        }

        override suspend fun setStorageFolderKey(key: String) {
            state.update { it.copy(storageFolderKey = key) }
        }

        override suspend fun setAnonymousDeviceId(id: String) {
            state.update { it.copy(anonymousDeviceId = id) }
        }
    }

    private class FakeDeviceInfoProvider(
        private val defaultName: String = "Pixel 8 Pro"
    ) : DeviceInfoProvider {
        override fun getDefaultDeviceName(): String = defaultName
        override fun getAndroidSdkInt(): Int = 36
    }

    @Test
    fun `uses Android model name by default when no custom name saved`() = runTest {
        val repository = DefaultSettingsRepository(
            preferencesDataSource = FakePreferencesDataSource(),
            deviceInfoProvider = FakeDeviceInfoProvider("Samsung SM-A556E")
        )

        val settings = repository.settings.first()
        assertEquals("Samsung SM-A556E", settings.deviceIdentity.displayName)
        assertEquals("Samsung SM-A556E", settings.deviceIdentity.defaultModelName)
        assertFalse(settings.deviceIdentity.isCustomName)
        assertEquals(ThemeMode.SYSTEM, settings.themeMode)
        assertEquals(StorageFolderOption.DOWNLOADS, settings.storageFolder)
    }

    @Test
    fun `updates and resets device name through use cases`() = runTest {
        val dataSource = FakePreferencesDataSource()
        val repository = DefaultSettingsRepository(
            preferencesDataSource = dataSource,
            deviceInfoProvider = FakeDeviceInfoProvider("Pixel 8")
        )
        val updateName = UpdateDeviceNameUseCase(repository)
        val resetName = ResetDeviceNameUseCase(repository)

        val invalidResult = updateName("   ")
        assertEquals(AppResult.Error(AppError.DeviceNameEmpty), invalidResult)

        val validResult = updateName("  HP Studio  ")
        assertEquals(AppResult.Success("HP Studio"), validResult)

        val updated = repository.settings.first()
        assertEquals("HP Studio", updated.deviceIdentity.displayName)
        assertTrue(updated.deviceIdentity.isCustomName)

        resetName()
        val afterReset = repository.settings.first()
        assertEquals("Pixel 8", afterReset.deviceIdentity.displayName)
        assertFalse(afterReset.deviceIdentity.isCustomName)
    }

    @Test
    fun `persists theme mode and storage folder preferences`() = runTest {
        val dataSource = FakePreferencesDataSource()
        val repository = DefaultSettingsRepository(
            preferencesDataSource = dataSource,
            deviceInfoProvider = FakeDeviceInfoProvider()
        )
        val updateTheme = UpdateThemeModeUseCase(repository)
        val updateFolder = UpdateStorageFolderUseCase(repository)

        updateTheme(ThemeMode.DARK)
        updateFolder(StorageFolderOption.DOCUMENTS)

        val settings = repository.settings.first()
        assertEquals(ThemeMode.DARK, settings.themeMode)
        assertEquals(StorageFolderOption.DOCUMENTS, settings.storageFolder)
    }
}
