package com.example.core.common

sealed interface AppResult<out T> {
    data class Success<T>(val data: T) : AppResult<T>
    data class Error(val error: AppError) : AppResult<Nothing>
}

sealed interface AppError {
    data object DeviceNameEmpty : AppError
    data class DeviceNameTooLong(val maxLength: Int) : AppError
    data object DeviceNameInvalidCharacters : AppError
    data class StorageWriteFailed(val cause: Throwable? = null) : AppError
}
