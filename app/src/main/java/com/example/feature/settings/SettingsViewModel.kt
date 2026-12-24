package com.example.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.common.AppError
import com.example.core.common.AppResult
import com.example.domain.model.DeviceIdentity
import com.example.domain.model.FilePickerMode
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.ThemeMode
import com.example.domain.usecase.DeviceNameValidator
import com.example.domain.usecase.GetDeviceSettingsUseCase
import com.example.domain.usecase.ResetDeviceNameUseCase
import com.example.domain.usecase.UpdateDeviceNameUseCase
import com.example.domain.usecase.UpdateFilePickerModeUseCase
import com.example.domain.usecase.UpdateStorageFolderUseCase
import com.example.domain.usecase.UpdateThemeModeUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface SettingsFeedback {
    data object NameSaved : SettingsFeedback
    data object NameReset : SettingsFeedback
    data object SaveFailed : SettingsFeedback
}

data class SettingsUiState(
    val deviceIdentity: DeviceIdentity = DeviceIdentity("", "", false),
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val storageFolder: StorageFolderOption = StorageFolderOption.DOWNLOADS,
    val filePickerMode: FilePickerMode = FilePickerMode.SYSTEM_DOCUMENT_PICKER,
    val isNameDialogOpen: Boolean = false,
    val draftDeviceName: String = "",
    val nameValidationError: AppError? = null,
    val isSaving: Boolean = false,
    val feedback: SettingsFeedback? = null
)

private data class SettingsDraftState(
    val isNameDialogOpen: Boolean = false,
    val draftDeviceName: String = "",
    val nameValidationError: AppError? = null,
    val isSaving: Boolean = false,
    val feedback: SettingsFeedback? = null
)

class SettingsViewModel(
    getDeviceSettingsUseCase: GetDeviceSettingsUseCase,
    private val updateDeviceNameUseCase: UpdateDeviceNameUseCase,
    private val resetDeviceNameUseCase: ResetDeviceNameUseCase,
    private val updateThemeModeUseCase: UpdateThemeModeUseCase,
    private val updateStorageFolderUseCase: UpdateStorageFolderUseCase,
    private val deviceNameValidator: DeviceNameValidator = DeviceNameValidator(),
    private val updateFilePickerModeUseCase: UpdateFilePickerModeUseCase? = null
) : ViewModel() {

    private val draftState = MutableStateFlow(SettingsDraftState())

    val uiState: StateFlow<SettingsUiState> = combine(
        getDeviceSettingsUseCase(),
        draftState
    ) { settings, draft ->
        SettingsUiState(
            deviceIdentity = settings.deviceIdentity,
            themeMode = settings.themeMode,
            storageFolder = settings.storageFolder,
            filePickerMode = settings.filePickerMode,
            isNameDialogOpen = draft.isNameDialogOpen,
            draftDeviceName = draft.draftDeviceName,
            nameValidationError = draft.nameValidationError,
            isSaving = draft.isSaving,
            feedback = draft.feedback
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState()
    )

    fun openDeviceNameDialog() {
        val currentName = uiState.value.deviceIdentity.displayName
        draftState.update {
            it.copy(
                isNameDialogOpen = true,
                draftDeviceName = currentName,
                nameValidationError = null
            )
        }
    }

    fun dismissDeviceNameDialog() {
        draftState.update {
            it.copy(
                isNameDialogOpen = false,
                nameValidationError = null,
                isSaving = false
            )
        }
    }

    fun onDraftDeviceNameChanged(value: String) {
        val validationError = when (val result = deviceNameValidator.validate(value)) {
            is AppResult.Error -> result.error
            is AppResult.Success -> null
        }
        draftState.update {
            it.copy(
                draftDeviceName = value,
                nameValidationError = validationError
            )
        }
    }

    fun saveDeviceName() {
        val rawInput = draftState.value.draftDeviceName
        when (val validation = deviceNameValidator.validate(rawInput)) {
            is AppResult.Error -> {
                draftState.update { it.copy(nameValidationError = validation.error) }
                return
            }

            is AppResult.Success -> {
                viewModelScope.launch {
                    draftState.update { it.copy(isSaving = true, nameValidationError = null) }
                    when (val result = updateDeviceNameUseCase(validation.data)) {
                        is AppResult.Success -> {
                            draftState.update {
                                it.copy(
                                    isNameDialogOpen = false,
                                    draftDeviceName = result.data,
                                    isSaving = false,
                                    feedback = SettingsFeedback.NameSaved
                                )
                            }
                        }

                        is AppResult.Error -> {
                            draftState.update {
                                it.copy(
                                    isSaving = false,
                                    nameValidationError = result.error,
                                    feedback = SettingsFeedback.SaveFailed
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun resetDeviceName() {
        viewModelScope.launch {
            draftState.update { it.copy(isSaving = true) }
            when (resetDeviceNameUseCase()) {
                is AppResult.Success -> {
                    draftState.update {
                        it.copy(
                            isNameDialogOpen = false,
                            nameValidationError = null,
                            isSaving = false,
                            feedback = SettingsFeedback.NameReset
                        )
                    }
                }

                is AppResult.Error -> {
                    draftState.update {
                        it.copy(
                            isSaving = false,
                            feedback = SettingsFeedback.SaveFailed
                        )
                    }
                }
            }
        }
    }

    fun selectThemeMode(themeMode: ThemeMode) {
        viewModelScope.launch {
            val result = updateThemeModeUseCase(themeMode)
            if (result is AppResult.Error) {
                draftState.update { it.copy(feedback = SettingsFeedback.SaveFailed) }
            }
        }
    }

    fun selectStorageFolder(folderOption: StorageFolderOption) {
        viewModelScope.launch {
            val result = updateStorageFolderUseCase(folderOption)
            if (result is AppResult.Error) {
                draftState.update { it.copy(feedback = SettingsFeedback.SaveFailed) }
            }
        }
    }

    fun selectFilePickerMode(mode: FilePickerMode) {
        val useCase = updateFilePickerModeUseCase ?: return
        viewModelScope.launch {
            val result = useCase(mode)
            if (result is AppResult.Error) {
                draftState.update { it.copy(feedback = SettingsFeedback.SaveFailed) }
            }
        }
    }

    fun consumeFeedback() {
        draftState.update { it.copy(feedback = null) }
    }

    companion object {
        fun factory(
            getDeviceSettingsUseCase: GetDeviceSettingsUseCase,
            updateDeviceNameUseCase: UpdateDeviceNameUseCase,
            resetDeviceNameUseCase: ResetDeviceNameUseCase,
            updateThemeModeUseCase: UpdateThemeModeUseCase,
            updateStorageFolderUseCase: UpdateStorageFolderUseCase,
            deviceNameValidator: DeviceNameValidator,
            updateFilePickerModeUseCase: UpdateFilePickerModeUseCase? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(
                    getDeviceSettingsUseCase = getDeviceSettingsUseCase,
                    updateDeviceNameUseCase = updateDeviceNameUseCase,
                    resetDeviceNameUseCase = resetDeviceNameUseCase,
                    updateThemeModeUseCase = updateThemeModeUseCase,
                    updateStorageFolderUseCase = updateStorageFolderUseCase,
                    deviceNameValidator = deviceNameValidator,
                    updateFilePickerModeUseCase = updateFilePickerModeUseCase
                ) as T
            }
        }
    }
}
