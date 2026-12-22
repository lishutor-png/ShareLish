package com.example.domain.usecase

import com.example.core.common.AppError
import com.example.core.common.AppResult

/**
 * Validates and normalizes user-entered device names before persisting to DataStore.
 */
class DeviceNameValidator(
    private val maxLength: Int = DEFAULT_MAX_LENGTH
) {
    fun validate(rawInput: String): AppResult<String> {
        val normalized = rawInput
            .trim()
            .replace(Regex("\\s+"), " ")

        if (normalized.isEmpty()) {
            return AppResult.Error(AppError.DeviceNameEmpty)
        }

        if (normalized.length > maxLength) {
            return AppResult.Error(AppError.DeviceNameTooLong(maxLength))
        }

        val hasControlChars = normalized.any { ch -> ch.isISOControl() }
        if (hasControlChars) {
            return AppResult.Error(AppError.DeviceNameInvalidCharacters)
        }

        return AppResult.Success(normalized)
    }

    companion object {
        const val DEFAULT_MAX_LENGTH = 40
    }
}
