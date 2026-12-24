package com.example.domain.usecase

import com.example.core.common.AppResult
import com.example.core.network.NetworkStatus
import com.example.domain.model.AppSettings
import com.example.domain.model.FilePickerMode
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.ThemeMode
import com.example.domain.model.TransferSummary
import com.example.domain.repository.NetworkRepository
import com.example.domain.repository.SettingsRepository
import com.example.domain.repository.TransferRepository
import kotlinx.coroutines.flow.Flow

class GetDeviceSettingsUseCase(
    private val settingsRepository: SettingsRepository
) {
    operator fun invoke(): Flow<AppSettings> = settingsRepository.settings
}

class UpdateDeviceNameUseCase(
    private val settingsRepository: SettingsRepository,
    private val validator: DeviceNameValidator = DeviceNameValidator()
) {
    suspend operator fun invoke(rawName: String): AppResult<String> {
        return when (val validation = validator.validate(rawName)) {
            is AppResult.Error -> validation
            is AppResult.Success -> {
                when (val saveResult = settingsRepository.updateDeviceName(validation.data)) {
                    is AppResult.Success -> AppResult.Success(validation.data)
                    is AppResult.Error -> saveResult
                }
            }
        }
    }
}

class ResetDeviceNameUseCase(
    private val settingsRepository: SettingsRepository
) {
    suspend operator fun invoke(): AppResult<Unit> = settingsRepository.resetDeviceName()
}

class UpdateThemeModeUseCase(
    private val settingsRepository: SettingsRepository
) {
    suspend operator fun invoke(themeMode: ThemeMode): AppResult<Unit> =
        settingsRepository.updateThemeMode(themeMode)
}

class UpdateStorageFolderUseCase(
    private val settingsRepository: SettingsRepository
) {
    suspend operator fun invoke(folderOption: StorageFolderOption): AppResult<Unit> =
        settingsRepository.updateStorageFolder(folderOption)
}

class UpdateFilePickerModeUseCase(
    private val settingsRepository: SettingsRepository
) {
    suspend operator fun invoke(mode: FilePickerMode): AppResult<Unit> =
        settingsRepository.updateFilePickerMode(mode)
}

class ObserveNetworkStatusUseCase(
    private val networkRepository: NetworkRepository
) {
    operator fun invoke(): Flow<NetworkStatus> = networkRepository.networkStatus
    fun currentStatus(): NetworkStatus = networkRepository.getCurrentStatus()
}

class GetLastTransferSummaryUseCase(
    private val transferRepository: TransferRepository
) {
    operator fun invoke(): Flow<TransferSummary?> = transferRepository.lastTransfer
}

class GetTransferHistoryUseCase(
    private val transferRepository: TransferRepository
) {
    operator fun invoke(): Flow<List<TransferSummary>> = transferRepository.transferHistory
}
