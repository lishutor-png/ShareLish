package com.example

import com.example.core.common.AppError
import com.example.core.common.AppResult
import com.example.core.common.DeviceInfoProvider
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.data.local.PreferencesDataSource
import com.example.data.local.StoredPreferences
import com.example.data.repository.DefaultNetworkRepository
import com.example.data.repository.DefaultSettingsRepository
import com.example.data.repository.DefaultTransferRepository
import com.example.domain.model.ThemeMode
import com.example.domain.usecase.GetDeviceSettingsUseCase
import com.example.domain.usecase.GetLastTransferSummaryUseCase
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import com.example.domain.usecase.ResetDeviceNameUseCase
import com.example.domain.usecase.UpdateDeviceNameUseCase
import com.example.domain.usecase.UpdateStorageFolderUseCase
import com.example.domain.usecase.UpdateThemeModeUseCase
import com.example.feature.home.HomeViewModel
import com.example.feature.settings.SettingsFeedback
import com.example.feature.settings.SettingsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelsTest {

    private val testDispatcher = StandardTestDispatcher()

    private class InMemoryPreferences : PreferencesDataSource {
        private val flow = MutableStateFlow(StoredPreferences())
        override val preferencesFlow: Flow<StoredPreferences> = flow
        override suspend fun setCustomDeviceName(name: String) {
            flow.update { it.copy(customDeviceName = name) }
        }
        override suspend fun clearCustomDeviceName() {
            flow.update { it.copy(customDeviceName = null) }
        }
        override suspend fun setThemeModeKey(key: String) {
            flow.update { it.copy(themeModeKey = key) }
        }
        override suspend fun setStorageFolderKey(key: String) {
            flow.update { it.copy(storageFolderKey = key) }
        }
        override suspend fun setAnonymousDeviceId(id: String) {
            flow.update { it.copy(anonymousDeviceId = id) }
        }
    }

    private class StaticDeviceInfo : DeviceInfoProvider {
        override fun getDefaultDeviceName(): String = "Default Phone"
        override fun getAndroidSdkInt(): Int = 36
    }

    private class StubNetworkMonitor : NetworkMonitor {
        val state = MutableStateFlow(
            NetworkStatus(
                connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
                isWifiConnected = true,
                isLocalNetworkAvailable = true
            )
        )
        override fun observeNetworkStatus(): Flow<NetworkStatus> = state
        override fun getCurrentNetworkStatus(): NetworkStatus = state.value
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `SettingsViewModel validates empty name and saves valid name`() = runTest {
        val repo = DefaultSettingsRepository(InMemoryPreferences(), StaticDeviceInfo())
        val viewModel = SettingsViewModel(
            getDeviceSettingsUseCase = GetDeviceSettingsUseCase(repo),
            updateDeviceNameUseCase = UpdateDeviceNameUseCase(repo),
            resetDeviceNameUseCase = ResetDeviceNameUseCase(repo),
            updateThemeModeUseCase = UpdateThemeModeUseCase(repo),
            updateStorageFolderUseCase = UpdateStorageFolderUseCase(repo)
        )

        val collectJob = launch { viewModel.uiState.collect {} }
        advanceUntilIdle()

        viewModel.openDeviceNameDialog()
        viewModel.onDraftDeviceNameChanged("   ")
        viewModel.saveDeviceName()
        advanceUntilIdle()

        assertEquals(AppError.DeviceNameEmpty, viewModel.uiState.value.nameValidationError)
        assertTrue(viewModel.uiState.value.isNameDialogOpen)

        viewModel.onDraftDeviceNameChanged("Tablet Lab")
        viewModel.saveDeviceName()
        advanceUntilIdle()

        assertEquals("Tablet Lab", viewModel.uiState.value.deviceIdentity.displayName)
        assertEquals(SettingsFeedback.NameSaved, viewModel.uiState.value.feedback)

        viewModel.selectThemeMode(ThemeMode.DARK)
        advanceUntilIdle()
        assertEquals(ThemeMode.DARK, viewModel.uiState.value.themeMode)

        collectJob.cancel()
    }

    @Test
    fun `HomeViewModel reflects network status and empty last transfer summary`() = runTest {
        val settingsRepo = DefaultSettingsRepository(InMemoryPreferences(), StaticDeviceInfo())
        val networkMonitor = StubNetworkMonitor()
        val networkRepo = DefaultNetworkRepository(networkMonitor)
        val transferRepo = DefaultTransferRepository()

        val viewModel = HomeViewModel(
            getDeviceSettingsUseCase = GetDeviceSettingsUseCase(settingsRepo),
            observeNetworkStatusUseCase = ObserveNetworkStatusUseCase(networkRepo),
            getLastTransferSummaryUseCase = GetLastTransferSummaryUseCase(transferRepo)
        )

        val collectJob = launch { viewModel.uiState.collect {} }
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("Default Phone", state.deviceIdentity.displayName)
        assertTrue(state.networkStatus.isWifiConnected)
        assertNull(state.lastTransfer)

        networkMonitor.state.value = NetworkStatus.Disconnected
        advanceUntilIdle()
        assertEquals(ConnectivityStatus.DISCONNECTED, viewModel.uiState.value.networkStatus.connectivityStatus)

        collectJob.cancel()
    }
}
